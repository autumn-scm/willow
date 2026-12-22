package com.willow.application.service;

import com.willow.domain.port.out.GuardrailRedactionPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class GuardrailsService {

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailsService.class);
    private static final String UNKNOWN_PROJECT = "unknown";
    private static final Pattern GITLAB_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9_-])gl(?:pat|rt)-[A-Za-z0-9_-]{20,}(?![A-Za-z0-9_-])");
    private static final Pattern AWS_KEY = Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b");
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z ]+ PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]+ PRIVATE KEY-----");
    private static final Pattern JDBC_CREDENTIALS = Pattern.compile("jdbc:[a-z0-9:]+://[^@\\s]+@", Pattern.CASE_INSENSITIVE);
    private static final Pattern GENERIC_SECRET = Pattern.compile(
            "(?i)\\b(password|secret|api[_-]?key|token|bearer)\\b(\\s*[:=]\\s*)['\"]?([^\\s'\"]{8,})['\"]?");
    private static final Pattern EMAIL = Pattern.compile(
            "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final Pattern INTERNAL_IP = Pattern.compile(
            "(?<![0-9.])(?:10(?:\\." + OCTET + "){3}|172\\.(?:1[6-9]|2[0-9]|3[01])"
                    + "(?:\\." + OCTET + "){2}|192\\.168(?:\\." + OCTET + "){2})(?![0-9.])");
    private static final Pattern LONG_TOKEN = Pattern.compile("(?<![A-Za-z0-9_])[A-Za-z0-9_+/=-]{20,}(?![A-Za-z0-9_])");

    private final GuardrailRedactionPort metrics;

    public GuardrailsService(GuardrailRedactionPort metrics) {
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
    }

    public String redact(String rawText) {
        return redact(rawText, UNKNOWN_PROJECT);
    }

    public String redact(String rawText, String projectId) {
        Objects.requireNonNull(rawText, "rawText must not be null");
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalArgumentException("projectId must not be blank");
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        String redacted = redactInto(rawText, counts);
        if (!counts.isEmpty()) {
            LOGGER.warn("Guardrails redacted sensitive content: projectId={}, matches={}", projectId, counts);
        }
        counts.forEach((tag, count) -> metrics.record(projectId, tag, count));
        return redacted;
    }

    /**
     * True when {@link #redact} would change the text. Unlike redact it records no KPI event, so it can be used to
     * validate text that is not leaving Willow (for example generated code).
     */
    public boolean containsSensitiveContent(String text) {
        Objects.requireNonNull(text, "text must not be null");
        return !redactInto(text, new LinkedHashMap<>()).equals(text);
    }

    private static String redactInto(String rawText, Map<String, Integer> counts) {
        String redacted = replace(rawText, GITLAB_TOKEN, "[REDACTED_GITLAB_TOKEN]", "GITLAB_TOKEN", counts);
        redacted = replace(redacted, AWS_KEY, "[REDACTED_AWS_KEY]", "AWS_KEY", counts);
        redacted = replace(redacted, PRIVATE_KEY, "[REDACTED_PRIVATE_KEY]", "PRIVATE_KEY", counts);
        redacted = replace(redacted, JDBC_CREDENTIALS, "[REDACTED_JDBC_URL]", "JDBC_URL", counts);
        redacted = replaceGenericSecrets(redacted, counts);
        redacted = replace(redacted, EMAIL, "[REDACTED_EMAIL]", "EMAIL", counts);
        redacted = replace(redacted, INTERNAL_IP, "[REDACTED_INTERNAL_IP]", "INTERNAL_IP", counts);
        redacted = redactHighEntropyTokens(redacted, counts);
        return redacted;
    }

    private static String replaceGenericSecrets(String input, Map<String, Integer> counts) {
        Matcher matcher = GENERIC_SECRET.matcher(input);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            if (looksLikeCode(matcher.group(3))) {
                // "token = request.getHeader(..." in source code is not a secret, and rewriting it would stop the
                // model's edits from matching the real file.
                matcher.appendReplacement(output, Matcher.quoteReplacement(matcher.group()));
                continue;
            }
            matcher.appendReplacement(output, Matcher.quoteReplacement(
                    matcher.group(1) + matcher.group(2) + "[REDACTED_SECRET]"));
            incrementCount(counts, "GENERIC_SECRET");
        }
        matcher.appendTail(output);
        return output.toString();
    }

    private static boolean looksLikeCode(String value) {
        return value.matches(".*[()\\[\\]{}<>;].*") || value.startsWith("[REDACTED_");
    }

    /** A repository path such as {@code src/main/java/com/acme/FooService.java} is long but is not a secret. */
    private static boolean looksLikePath(String token) {
        if (token.indexOf('/') < 0) {
            return false;
        }
        for (String segment : token.split("/")) {
            if (!segment.matches("[A-Za-z_.-][A-Za-z0-9_.-]*")) {
                return false;
            }
        }
        return true;
    }

    private static String redactHighEntropyTokens(String input, Map<String, Integer> counts) {
        Matcher matcher = LONG_TOKEN.matcher(input);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String token = matcher.group();
            if (!looksLikePath(token) && shannonEntropy(token) > 4.5) {
                matcher.appendReplacement(output, "[REDACTED_HIGH_ENTROPY]");
                incrementCount(counts, "HIGH_ENTROPY_TOKEN");
            } else {
                matcher.appendReplacement(output, Matcher.quoteReplacement(token));
            }
        }
        matcher.appendTail(output);
        return output.toString();
    }

    private static String replace(
            String input, Pattern pattern, String replacement, String tag, Map<String, Integer> counts) {
        Matcher matcher = pattern.matcher(input);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
            incrementCount(counts, tag);
        }
        matcher.appendTail(output);
        return output.toString();
    }

    private static void incrementCount(Map<String, Integer> counts, String tag) {
        counts.put(tag, counts.getOrDefault(tag, 0) + 1);
    }

    private static double shannonEntropy(String token) {
        int[] frequencies = new int[128];
        for (int i = 0; i < token.length(); i++) {
            frequencies[token.charAt(i)]++;
        }
        double entropy = 0;
        for (int frequency : frequencies) {
            if (frequency > 0) {
                double probability = (double) frequency / token.length();
                entropy -= probability * (Math.log(probability) / Math.log(2));
            }
        }
        return entropy;
    }
}
