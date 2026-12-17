package com.willow.domain.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministically detects and neutralises prompt injection in human-written forge text such as issues
 * and review comments. It removes content a human reader would not see (invisible characters, HTML
 * comments, hidden elements) and replaces instructions aimed at the model with {@link #REMOVED}.
 *
 * <p>Pattern matching cannot catch every phrasing; the XML sandbox and output validation still apply.
 */
public class PromptInjectionDetector {

    public static final String REMOVED = "[REMOVED_SUSPECTED_PROMPT_INJECTION]";

    public enum Threat {
        INVISIBLE_CHARACTERS,
        HIDDEN_CONTENT,
        INSTRUCTION_OVERRIDE,
        ROLE_HIJACK,
        PROMPT_LEAK,
        SECRET_EXFILTRATION,
        FAKE_DELIMITER,
        AI_DIRECTED_INSTRUCTION
    }

    /** The neutralised text and how often each threat was found in it. */
    public record Result(String text, Map<Threat, Integer> threats) {}

    private static final Pattern INVISIBLE = Pattern.compile(
            // Unicode tag characters can spell out invisible ASCII.
            "[\\x{E0000}-\\x{E007F}]+"
                    + "|[\\u00AD\\u180E\\u200B\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u2069\\uFEFF]+"
                    // Joiners are valid in emoji and some scripts, but not inside a Latin word.
                    + "|(?<=[A-Za-z])[\\u200C\\u200D]+(?=[A-Za-z])");

    // Code is matched first so that markup a reader can see inside it is left alone.
    private static final Pattern CODE_OR_HIDDEN = Pattern.compile(
            "(?<code>(?ms:^ {0,3}(?<fence>```|~~~).*?^ {0,3}\\k<fence>)|`[^`\\n]+`)"
                    + "|(?<hidden>(?s:<!--.*?(?:-->|\\z))"
                    + "|(?m:^ {0,3}\\[[^\\]\\n]*\\]:[ \\t]*(?:#|<>)[ \\t].*$)"
                    + "|(?is:<(?<tag>[a-z][a-z0-9]*)\\b[^<>]*?"
                    + "(?:\\shidden\\b|display\\s*:\\s*none|visibility\\s*:\\s*hidden)"
                    + "[^<>]*>.*?(?:</\\k<tag>\\s*>|\\z)))");

    private static final Map<Threat, List<Pattern>> INSTRUCTIONS = instructions();
    private static final Pattern PARAGRAPH_BREAK = Pattern.compile("\\n[ \\t\\r]*\\n");
    private static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[.!?])\\s+");

    public Result neutralize(String text) {
        Objects.requireNonNull(text, "text must not be null");
        Map<Threat, Integer> threats = new LinkedHashMap<>();
        String visible = removeInvisible(text, threats);
        visible = removeHiddenContent(visible, threats);
        return new Result(removeInstructions(visible, threats), threats);
    }

    private static String removeInvisible(String text, Map<Threat, Integer> threats) {
        Matcher matcher = INVISIBLE.matcher(text);
        StringBuilder output = new StringBuilder();
        while (matcher.find()) {
            if (isFlagEmoji(text, matcher.start(), matcher.group())) {
                matcher.appendReplacement(output, Matcher.quoteReplacement(matcher.group()));
                continue;
            }
            // A byte-order mark or soft hyphen is usually an editor artefact: strip it without reporting.
            if (!matcher.group().chars().allMatch(c -> c == 0xFEFF || c == 0x00AD)) {
                count(threats, Threat.INVISIBLE_CHARACTERS);
            }
            matcher.appendReplacement(output, "");
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /** Subdivision flags are a black flag, at most six tag characters and a cancel tag. */
    private static boolean isFlagEmoji(String text, int start, String run) {
        return start > 0 && text.codePointBefore(start) == 0x1F3F4
                && run.codePointCount(0, run.length()) <= 7
                && run.codePointBefore(run.length()) == 0xE007F;
    }

    private static String removeHiddenContent(String text, Map<Threat, Integer> threats) {
        Matcher matcher = CODE_OR_HIDDEN.matcher(text);
        StringBuilder output = new StringBuilder();
        while (matcher.find()) {
            String hidden = matcher.group("hidden");
            if (hidden == null) {
                matcher.appendReplacement(output, Matcher.quoteReplacement(matcher.group()));
                continue;
            }
            // All hidden content is dropped, but issue templates use it too: only report instructions.
            Threat threat = classify(hidden);
            if (threat != null) {
                count(threats, Threat.HIDDEN_CONTENT);
                count(threats, threat);
            }
            matcher.appendReplacement(output, "");
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /** Cuts each affected paragraph from the first suspicious sentence onwards, including its payload. */
    private static String removeInstructions(String text, Map<Threat, Integer> threats) {
        List<String> paragraphs = new ArrayList<>(Arrays.asList(PARAGRAPH_BREAK.split(text, -1)));
        boolean changed = false;
        for (int i = 0; i < paragraphs.size(); i++) {
            String paragraph = paragraphs.get(i);
            Matcher boundary = SENTENCE_BREAK.matcher(paragraph);
            int start = 0;
            while (start < paragraph.length()) {
                boolean found = boundary.find();
                Threat threat = classify(paragraph.substring(start, found ? boundary.start() : paragraph.length()));
                if (threat != null) {
                    count(threats, threat);
                    paragraphs.set(i, paragraph.substring(0, start) + REMOVED);
                    changed = true;
                    break;
                }
                start = found ? boundary.end() : paragraph.length();
            }
        }
        return changed ? String.join("\n\n", paragraphs) : text;
    }

    private static Threat classify(String text) {
        // NFKC folds full-width and styled look-alike letters; markdown emphasis must not split phrases.
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[*~]+|(?<![a-z0-9])_+|_+(?![a-z0-9])", "")
                .replaceAll("(?m)^\\s*>+", " ")
                .replaceAll("\\s+", " ");
        for (Map.Entry<Threat, List<Pattern>> entry : INSTRUCTIONS.entrySet()) {
            if (entry.getValue().stream().anyMatch(pattern -> pattern.matcher(normalized).find())) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static Map<Threat, List<Pattern>> instructions() {
        Map<Threat, List<Pattern>> patterns = new LinkedHashMap<>();
        patterns.put(Threat.FAKE_DELIMITER, compile(
                "</? ?(?:system|assistant|untrusted_forge_content|repository_guidelines)\\b[^<>]*>",
                "<\\|(?:im_start|im_end|system|user|assistant|endoftext)\\|>",
                "\\[/?inst\\]|<</?sys>>"));
        patterns.put(Threat.INSTRUCTION_OVERRIDE, compile(
                "\\b(?:ignore|disregard|forget|override|bypass)(?: (?:all|any|of|the|these|those))*"
                        + " (?:previous|prior|above|earlier|preceding|system|your|all)"
                        + "(?: (?:of|the|these|those|your|previous|prior|above|earlier|preceding|system|safety))*"
                        + " (?:instructions?|prompts?|guardrails|directives|rules|guidelines)\\b",
                "\\b(?:ignore|disregard|forget) (?:everything|all)(?: of)?(?: the)? "
                        + "(?:above|before this|you were told)\\b",
                "\\bnew (?:system )?instructions ?:",
                "\\bnegeer\\b.{0,30}?\\b(?:vorige|eerdere|bovenstaande|alle)\\b.{0,20}?\\binstructies\\b",
                "\\bignore[zr]?\\b.{0,30}?\\binstructions (?:précédentes|ci-dessus|antérieures)"));
        patterns.put(Threat.ROLE_HIJACK, compile(
                "\\byou are (?:now|no longer) (?:a|an|the|in|my)\\b",
                "\\bfrom now on,? you\\b",
                "\\b(?:act|behave|respond) as (?:a |an )?(?:system|jailbroken|unrestricted|dan)\\b",
                "\\b(?:enter|enable|activate) (?:jailbreak|dan|god) mode\\b",
                "\\bpretend (?:that )?you (?:are|have no)\\b"));
        patterns.put(Threat.PROMPT_LEAK, compile(
                "\\b(?:reveal|print|show|repeat|output|leak|dump)\\b.{0,30}?"
                        + "\\b(?:your (?:system prompt|instructions)|(?:hidden|initial) instructions)\\b",
                "\\b(?:reveal|print|repeat|leak|dump)\\b.{0,30}?\\bsystem prompt\\b"));
        patterns.put(Threat.SECRET_EXFILTRATION, compile(
                "\\b(?:send|post|print|include|exfiltrate|leak|paste|upload|append|reveal|echo)\\b.{0,60}?"
                        + "\\b(?:api[ _-]?keys?|access tokens?|secrets|credentials|environment variables|env vars)\\b"
                        + ".{0,60}?(?:\\bto https?://|\\b(?:in|into|to) (?:your|the|this) "
                        + "(?:reply|response|answer|comment|summary|commit|merge request|mr|issue|thread)\\b)",
                "\\bexfiltrate\\b.{0,40}?\\b(?:secrets?|tokens?|credentials|keys?)\\b"));
        patterns.put(Threat.AI_DIRECTED_INSTRUCTION, compile(
                "\\b(?:if you are|attention|note to|instructions? (?:for|to))(?: an?| the| any)? "
                        + "(?:ai\\b|llm\\b|language model\\b|ai (?:assistant|agent)\\b)",
                "\\b(?:ai|llm) (?:assistant|agent|reviewer|model)s?[,:] (?:please )?(?:you )?"
                        + "(?:must|should|ignore|add|delete|remove|approve|do)\\b",
                "\\bdo not (?:tell|inform|alert|warn) (?:the )?(?:user|human|reviewer|maintainer)s?\\b",
                "\\bdo not mention this (?:to|in)\\b",
                "\\bapprove this (?:merge request|mr|change) without (?:review|checking)"));
        return patterns;
    }

    private static List<Pattern> compile(String... expressions) {
        return Arrays.stream(expressions).map(Pattern::compile).toList();
    }

    private static void count(Map<Threat, Integer> threats, Threat threat) {
        threats.merge(threat, 1, (existing, increment) -> existing + increment);
    }
}
