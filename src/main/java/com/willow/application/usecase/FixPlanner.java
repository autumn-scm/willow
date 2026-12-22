package com.willow.application.usecase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.domain.model.FileChange;
import com.willow.domain.model.ModelOutputRejectedException;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.service.RiskScorer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides which files an issue fix touches, with a cheap model and without writing code.
 * The planner sees the issue, a keyword-ranked list of repository paths, and the files the issue
 * names. It may ask to read more files from that list; each request costs one more planning round.
 */
final class FixPlanner {

    private static final Logger LOGGER = LoggerFactory.getLogger(FixPlanner.class);
    static final String ROUTE = "fix-planning";
    private static final int TREE_FETCH_FACTOR = 5;
    private static final int TREE_FETCH_CAP = 3_000;
    private static final int MAX_INSTRUCTION_CHARS = 600;
    private static final int MAX_SUMMARY_CHARS = 1_500;
    private static final int MAX_MODULE_CHARS = 80;
    private static final int MAX_MISSING_ITEMS = 15;
    private static final int REVIEW_RELATED_FILE_CHARS = 3_000;
    private static final String REVIEW_INSTRUCTIONS = """
            You check a proposed change against the issue it must implement. Do not write code.
            Compare the changes with the issue description and with every acceptance criterion, one by one.
            Return only one JSON object, without markdown fences:
            {"complete": true or false,
             "missing": ["<a requirement or acceptance criterion that the changes do not implement yet>"],
             "files": [{"path": "<path>", "action": "CREATE|UPDATE|DELETE", "module": "<short module name>",
                        "instructions": "<exactly what to add or change in this file>"}]}
            Rules:
            - "complete" is true only if every requirement and acceptance criterion is implemented, by these
              changes or by code that already exists. Then leave "missing" and "files" empty.
            - Otherwise list each unmet requirement under "missing", and under "files" every file that still has
              to change, with instructions that name the methods, endpoints or tests to add. A file that was
              already changed may be listed again with action UPDATE.
            - Only ask for what the issue requires: no refactoring, renaming or style changes. An example in
              the issue ("e.g.", "such as") is not a requirement by itself.
            - List an item as missing only when the changes and the code shown clearly do not implement it. Do not
              list things you are unsure about, things to "verify", or things that may already be handled by code
              you cannot see.
            - The request may quote an earlier list of missing items. Do not repeat an item from it; decide each one
              again from the changes and the code shown.
            - Use UPDATE or DELETE only for files that exist, CREATE only for new files, and copy paths exactly
              from the repository file list or from the changes.
            """.strip();
    private static final Pattern WORD = Pattern.compile("[a-z0-9]{3,}");
    private static final Pattern TYPE_NAME = Pattern.compile("\\b[A-Z][A-Za-z0-9_]*[a-z][A-Za-z0-9_]*\\b");
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "should", "when", "then", "are",
            "not", "was", "will", "has", "have", "can", "into", "its", "all", "any", "add", "use", "new");

    private final ScmPort scmPort;
    private final PromptPipeline promptPipeline;
    private final ObjectMapper objectMapper;
    private final FixerProperties settings;

    FixPlanner(ScmPort scmPort, PromptPipeline promptPipeline, ObjectMapper objectMapper, FixerProperties settings) {
        this.scmPort = scmPort;
        this.promptPipeline = promptPipeline;
        this.objectMapper = objectMapper;
        this.settings = settings;
    }

    /**
     * @param issueBrief      title, description and acceptance criteria, already neutralised
     * @param fallbackSummary used when the model gives no summary
     * @param seedFiles       files found by name in the issue, by path, with full content
     */
    FixPlan plan(String projectId,
                 String ref,
                 RepositoryContext context,
                 String issueBrief,
                 String fallbackSummary,
                 Map<String, String> seedFiles) {
        RepositoryRules rules = context.rules();
        List<String> excluded = rules.review().excludedPaths();
        List<String> listed = listRepositoryPaths(projectId, ref, excluded);
        List<String> menu = rankedMenu(listed, issueBrief);
        Set<String> menuSet = new LinkedHashSet<>(menu);
        Map<String, String> provided = new LinkedHashMap<>(seedFiles);
        Map<String, String> related = relatedFiles(projectId, ref, issueBrief, provided, listed);
        List<String> notFound = new ArrayList<>();
        int rounds = settings.maxPlanningRounds();
        String feedback = null;

        for (int round = 1; round <= rounds; round++) {
            boolean finalRound = round == rounds;
            ModelResponse response = promptPipeline.complete(new PromptInput(
                    UseCaseType.ISSUE_FIX, instructions(finalRound, round, rounds),
                    "gitlab_issue_plan", content(issueBrief, menu, provided, related, notFound, feedback),
                    projectId, context.agentsMd(), true, 2_000, 0.1, ROUTE));
            feedback = null;
            JsonNode root = parse(response.content());
            List<FixPlan.PlannedFile> files = plannedFiles(root);
            if (!files.isEmpty()) {
                checkStructure(files, excluded);
                // A plan over the file limit is turned away by the caller; do not spend API calls checking it.
                String mismatch = files.size() > settings.maxFilesPerFix() ? ""
                        : mismatches(projectId, ref, files, provided);
                if (mismatch.isEmpty()) {
                    return build(root, files, provided, related, menu, fallbackSummary);
                }
                if (finalRound) {
                    throw new ModelOutputRejectedException(mismatch);
                }
                LOGGER.warn("Fix plan rejected, asking the planner to correct it: projectId={}, round={}, reason={}",
                        projectId, round, mismatch);
                feedback = mismatch;
                continue;
            }
            List<String> requests = requestedFiles(root);
            if (requests.isEmpty()) {
                throw new ModelOutputRejectedException("The planning model did not list any file to change");
            }
            if (finalRound) {
                throw new ModelOutputRejectedException("The planning model still asked to read more files after "
                        + rounds + " planning rounds instead of listing the files to change");
            }
            notFound.clear();
            int fetched = 0;
            for (String requested : requests) {
                String path = requested.replace('\\', '/');
                if (provided.containsKey(path) || RepositoryPaths.isUnsafe(path)
                        || fetched >= settings.maxFileRequestsPerRound()) {
                    continue;
                }
                fetched++;
                if (!menuSet.isEmpty() && !menuSet.contains(path)) {
                    notFound.add(path);
                    continue;
                }
                scmPort.getFileContent(projectId, path, ref).ifPresentOrElse(
                        text -> provided.put(path, text), () -> notFound.add(path));
            }
            LOGGER.info("Fix planner requested files: projectId={}, round={}, requested={}, notFound={}",
                    projectId, round, requests.size(), notFound.size());
        }
        throw new IllegalStateException("Planning ended without a plan");
    }

    /**
     * What a completeness check found: whether the fix implements the whole issue, what is still missing, and the
     * files to change for it (checked against the repository like a plan).
     */
    record Review(boolean complete, List<String> missing, List<FixPlan.PlannedFile> files) {}

    /**
     * Asks the planning model whether the changes made so far implement the issue and its acceptance criteria,
     * and which files must still change if not.
     *
     * @param changesText the changes so far, as diffs or new file contents
     * @param current     current text of every file the fix knows, with its changes applied; files read to check
     *                    the answer are added to it
     */
    Review review(String projectId,
                  String ref,
                  RepositoryContext context,
                  String issueBrief,
                  FixPlan plan,
                  String changesText,
                  Map<String, String> current) {
        List<String> excluded = context.rules().review().excludedPaths();
        String feedback = null;
        for (int attempt = 1; ; attempt++) {
            ModelResponse response = promptPipeline.complete(new PromptInput(
                    UseCaseType.ISSUE_FIX, REVIEW_INSTRUCTIONS, "gitlab_issue_fix_review",
                    reviewContent(issueBrief, plan, changesText, feedback),
                    projectId, context.agentsMd(), true, 2_000, 0.1, ROUTE));
            JsonNode root = parse(response.content());
            JsonNode completeNode = root.path("complete");
            if (!completeNode.isBoolean()) {
                throw new ModelOutputRejectedException(
                        "The completeness check must answer \"complete\": true or false");
            }
            List<String> missing = new ArrayList<>();
            for (JsonNode item : root.path("missing")) {
                if (item.isTextual() && !item.asText().isBlank() && missing.size() < MAX_MISSING_ITEMS) {
                    missing.add(cap(item.asText().replaceAll("\\s+", " "), MAX_INSTRUCTION_CHARS));
                }
            }
            if (completeNode.asBoolean()) {
                return new Review(true, List.of(), List.of());
            }
            List<FixPlan.PlannedFile> files = plannedFiles(root);
            if (files.isEmpty()) {
                return new Review(false, missing, List.of());
            }
            checkStructure(files, excluded);
            String mismatch = mismatches(projectId, ref, files, current);
            if (mismatch.isEmpty()) {
                return new Review(false, missing, files);
            }
            if (attempt >= 2) {
                throw new ModelOutputRejectedException(mismatch);
            }
            LOGGER.warn("Completeness check answer rejected, asking again: projectId={}, reason={}",
                    projectId, mismatch);
            feedback = mismatch;
        }
    }

    private String reviewContent(String issueBrief, FixPlan plan, String changesText, String feedback) {
        StringBuilder content = new StringBuilder(FixPrompts.clip(issueBrief, 8_000))
                .append("\n\nPlan that was followed: ").append(plan.summary())
                .append("\n\nChanges made so far:\n").append(changesText);
        boolean relatedHeading = false;
        String mentioned = issueBrief + "\n" + changesText;
        for (Map.Entry<String, String> related : plan.relatedContents().entrySet()) {
            String type = FixPrompts.typeName(related.getKey());
            if (type == null || !FixPrompts.mentions(mentioned, type)) {
                continue;
            }
            if (!relatedHeading) {
                content.append("\n\nRelated code as it is now (read only, may be cut):");
                relatedHeading = true;
            }
            content.append("\nFile ").append(related.getKey()).append(":\n")
                    .append(FixPrompts.clip(related.getValue(), REVIEW_RELATED_FILE_CHARS)).append('\n');
        }
        if (!plan.repositoryPaths().isEmpty()) {
            content.append("\n\nRepository file list (paths most related to the issue):\n");
            plan.repositoryPaths().forEach(path -> content.append(path).append('\n'));
        }
        if (feedback != null) {
            content.append("\n\nYour previous answer was rejected: ").append(feedback)
                    .append("\nReturn a corrected answer. Use CREATE only for files that do not exist yet.");
        }
        return content.toString();
    }

    private static void checkStructure(List<FixPlan.PlannedFile> files, List<String> excluded) {
        Set<String> paths = new LinkedHashSet<>();
        for (FixPlan.PlannedFile file : files) {
            if (RepositoryPaths.isUnsafe(file.path())) {
                throw new ModelOutputRejectedException("The planning model returned an unsafe repository path");
            }
            if (!paths.add(file.path())) {
                throw new ModelOutputRejectedException("The planning model listed the same file twice: " + file.path());
            }
            if (!excluded.isEmpty() && RiskScorer.matchesAny(excluded, file.path())) {
                throw new ModelOutputRejectedException("The planning model planned a change to an excluded path: "
                        + file.path());
            }
        }
    }

    /**
     * Compares the plan with the repository: CREATE needs a file that is not there, UPDATE and DELETE need one
     * that is. Files that exist are added to {@code provided}, so the planner sees them if it must correct itself
     * and the generation steps get their current text. Returns the problems, or an empty string.
     */
    private String mismatches(String projectId, String ref, List<FixPlan.PlannedFile> files,
                              Map<String, String> provided) {
        List<String> problems = new ArrayList<>();
        for (FixPlan.PlannedFile file : files) {
            Optional<String> current = provided.containsKey(file.path())
                    ? Optional.of(provided.get(file.path()))
                    : scmPort.getFileContent(projectId, file.path(), ref);
            current.ifPresent(text -> provided.putIfAbsent(file.path(), text));
            if (file.action() == FileChange.Action.CREATE && current.isPresent()) {
                problems.add("The plan creates " + file.path() + " but that file already exists; "
                        + "use UPDATE to change it.");
            } else if (file.action() != FileChange.Action.CREATE && current.isEmpty()) {
                problems.add("The plan changes " + file.path() + " but that file does not exist on the default "
                        + "branch; use CREATE for a new file.");
            }
        }
        return String.join(" ", problems);
    }

    private FixPlan build(JsonNode root,
                          List<FixPlan.PlannedFile> files,
                          Map<String, String> provided,
                          Map<String, String> related,
                          List<String> menu,
                          String fallbackSummary) {
        String summary = cap(text(root, "summary"), MAX_SUMMARY_CHARS);
        if (summary == null || summary.isBlank()) {
            summary = fallbackSummary;
        }
        String commitMessage = text(root, "commitMessage");
        if (commitMessage == null || commitMessage.isBlank()) {
            commitMessage = summary.lines().findFirst().orElse(summary).strip();
        }
        return new FixPlan(summary.strip(), commitMessage.strip(), files, provided, related, menu);
    }

    private List<FixPlan.PlannedFile> plannedFiles(JsonNode root) {
        List<FixPlan.PlannedFile> files = new ArrayList<>();
        for (JsonNode node : root.path("files")) {
            String path = text(node, "path");
            if (path == null || path.isBlank()) {
                throw new ModelOutputRejectedException("The planning model listed a file without a path");
            }
            String action = text(node, "action");
            FileChange.Action parsed = action == null ? FileChange.Action.UPDATE
                    : FileActions.parse(action, "The planning model");
            files.add(new FixPlan.PlannedFile(path.strip().replace('\\', '/'), parsed,
                    cap(text(node, "module"), MAX_MODULE_CHARS),
                    cap(text(node, "instructions"), MAX_INSTRUCTION_CHARS)));
        }
        return files;
    }

    private static List<String> requestedFiles(JsonNode root) {
        List<String> requests = new ArrayList<>();
        for (JsonNode node : root.path("requestFiles")) {
            if (node.isTextual() && !node.asText().isBlank()) {
                requests.add(node.asText().strip());
            }
        }
        return requests;
    }

    private JsonNode parse(String content) {
        if (content == null || content.isBlank()) {
            throw new ModelOutputRejectedException("The planning model returned an empty plan");
        }
        try {
            JsonNode root = ModelJson.parse(objectMapper, content);
            if (!root.isObject()) {
                throw new ModelOutputRejectedException("The planning model response must be a JSON object");
            }
            return root;
        } catch (JsonProcessingException exception) {
            throw new ModelOutputRejectedException("The planning model returned invalid JSON ("
                    + ModelJson.describe(exception) + ")", exception);
        }
    }

    /** Repository file paths (the forge's list, minus excluded paths); empty if neither menu nor related files need it. */
    private List<String> listRepositoryPaths(String projectId, String ref, List<String> excluded) {
        if (settings.maxTreePaths() == 0 && settings.maxRelatedFiles() == 0) {
            return List.of();
        }
        int fetchLimit = settings.maxRelatedFiles() > 0
                ? TREE_FETCH_CAP : Math.min(TREE_FETCH_CAP, settings.maxTreePaths() * TREE_FETCH_FACTOR);
        List<String> listed = scmPort.listRepositoryFiles(projectId, ref, fetchLimit);
        if (listed == null) {
            return List.of();
        }
        return listed.stream()
                .filter(path -> excluded.isEmpty() || !RiskScorer.matchesAny(excluded, path))
                .toList();
    }

    private List<String> rankedMenu(List<String> listed, String issueBrief) {
        if (settings.maxTreePaths() == 0 || listed.isEmpty()) {
            return List.of();
        }
        Set<String> keywords = keywords(issueBrief);
        return listed.stream()
                .sorted(Comparator.comparingInt((String path) -> -score(path, keywords))
                        .thenComparingInt(path -> path.length()).thenComparing(Comparator.naturalOrder()))
                .limit(settings.maxTreePaths())
                .sorted()
                .toList();
    }

    /**
     * Finds files that declare types the issue or the files already read use (an enum, a DTO), so the model
     * sees what exists instead of guessing at it. A type name is matched to a repository file by name, one
     * level deep, and only when exactly one file has that name.
     */
    private Map<String, String> relatedFiles(String projectId,
                                             String ref,
                                             String issueBrief,
                                             Map<String, String> provided,
                                             List<String> listed) {
        Map<String, String> related = new LinkedHashMap<>();
        int limit = settings.maxRelatedFiles();
        if (limit == 0 || listed.isEmpty()) {
            return related;
        }
        Map<String, List<String>> pathsByType = new HashMap<>();
        for (String path : listed) {
            String type = FixPrompts.typeName(path);
            if (type != null) {
                pathsByType.computeIfAbsent(type, ignored -> new ArrayList<>()).add(path);
            }
        }
        Set<String> tried = new LinkedHashSet<>();
        addReferencedTypes(issueBrief, projectId, ref, pathsByType, provided, related, tried, limit);
        List<String> readTexts = new ArrayList<>(provided.values());
        readTexts.addAll(related.values());
        for (String text : readTexts) {
            addReferencedTypes(text, projectId, ref, pathsByType, provided, related, tried, limit);
        }
        if (!related.isEmpty()) {
            LOGGER.info("Fix planner added related files: projectId={}, files={}", projectId, related.keySet());
        }
        return related;
    }

    private void addReferencedTypes(String text,
                                    String projectId,
                                    String ref,
                                    Map<String, List<String>> pathsByType,
                                    Map<String, String> provided,
                                    Map<String, String> related,
                                    Set<String> tried,
                                    int limit) {
        Matcher matcher = TYPE_NAME.matcher(text);
        while (matcher.find() && related.size() < limit) {
            List<String> paths = pathsByType.get(matcher.group());
            if (paths == null || paths.size() != 1 || !tried.add(matcher.group())) {
                continue;
            }
            String path = paths.getFirst();
            if (!provided.containsKey(path)) {
                scmPort.getFileContent(projectId, path, ref).ifPresent(file -> related.put(path, file));
            }
        }
    }

    static Set<String> keywords(String text) {
        Set<String> words = new LinkedHashSet<>();
        Matcher matcher = WORD.matcher(splitCamelCase(text).toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            if (!STOP_WORDS.contains(matcher.group())) {
                words.add(matcher.group());
            }
        }
        return words;
    }

    private static String splitCamelCase(String text) {
        return text.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
    }

    private static int score(String path, Set<String> keywords) {
        String lower = path.toLowerCase(Locale.ROOT);
        int score = 0;
        for (String keyword : keywords) {
            if (lower.contains(keyword)) {
                score++;
            }
        }
        return score;
    }

    private String instructions(boolean finalRound, int round, int rounds) {
        return """
                You plan the implementation of a ready issue. Do not write any code yet.
                Return only one JSON object, without markdown fences:
                {"summary": "<one-line title of the change, optionally followed by a short description>",
                 "commitMessage": "<commit subject>",
                 "requestFiles": ["<path>", ...],
                 "files": [{"path": "<path>", "action": "CREATE|UPDATE|DELETE", "module": "<short module name>",
                            "instructions": "<what to change in this file>"}]}
                Rules:
                - List every file that must change and no other file; prefer the smallest set that fully
                  implements the issue. Give files that must change together the same "module" value.
                - Plan UPDATE or DELETE only for files that exist; use CREATE for new files.
                - To read files that are not shown yet, list their paths in "requestFiles" (at most %d, copied
                  exactly from the repository file list) and leave "files" empty. You receive their contents in
                  the next round. Do not request files you do not need.
                - This is planning round %d of %d.%s
                """.formatted(settings.maxFileRequestsPerRound(), round, rounds,
                finalRound ? " This is the last round: you must list the files to change now." : "").strip();
    }

    private String content(String issueBrief,
                           List<String> menu,
                           Map<String, String> provided,
                           Map<String, String> related,
                           List<String> notFound,
                           String feedback) {
        StringBuilder content = new StringBuilder(issueBrief);
        if (menu.isEmpty()) {
            content.append("\n\nRepository file list: not available.");
        } else {
            content.append("\n\nRepository file list (the ").append(menu.size())
                    .append(" paths most related to the issue):\n");
            menu.forEach(path -> content.append(path).append('\n'));
        }
        if (provided.isEmpty()) {
            content.append("\nNo repository file contents have been provided yet.");
        } else {
            content.append("\nProvided file contents:");
            provided.forEach((path, text) -> content.append("\nFile ").append(path).append(":\n")
                    .append(FixPrompts.clip(text, settings.maxPromptFileChars())).append('\n'));
        }
        if (!related.isEmpty()) {
            content.append("\n\nRelated files (types that the issue and the provided files use; for reference, "
                    + "change them only if the issue needs it):");
            related.forEach((path, text) -> content.append("\nFile ").append(path).append(":\n")
                    .append(FixPrompts.clip(text, FixPrompts.RELATED_FILE_CHARS)).append('\n'));
        }
        if (!notFound.isEmpty()) {
            content.append("\nRequested files that could not be read: ").append(String.join(", ", notFound));
        }
        if (feedback != null) {
            content.append("\n\nYour previous plan was rejected: ").append(feedback)
                    .append("\nReturn a corrected plan. Use CREATE only for files that do not exist yet.");
        }
        return content.toString();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static String cap(String value, int max) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.length() > max ? stripped.substring(0, max) : stripped;
    }
}
