package com.willow.application.usecase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.GuardrailsService;
import com.willow.application.service.PromptInjectionGuard;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.UseCaseFailureNotifier;
import com.willow.application.service.WebhookTask;
import com.willow.application.service.WebhookTaskHandler;
import com.willow.domain.model.DiffFile;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.RiskLevel;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.port.out.TrackerPort;
import com.willow.domain.service.ConventionChecker;
import com.willow.domain.service.RiskScorer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@ConditionalOnMissingBean(name = "reviewHandler")
public class ReviewService implements WebhookTaskHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReviewService.class);

    private final ScmPort scmPort;
    private final TrackerPort trackerPort;
    private final RulesLoaderService rulesLoader;
    private final PromptPipeline promptPipeline;
    private final RiskScorer riskScorer;
    private final ConventionChecker conventionChecker;
    private final ObjectMapper objectMapper;
    private final BotIdentity botIdentity;
    private final UseCaseFailureNotifier failureNotifier;
    private final PromptInjectionGuard injectionGuard;

    public ReviewService(ScmPort scmPort,
                         TrackerPort trackerPort,
                         RulesLoaderService rulesLoader,
                         PromptPipeline promptPipeline,
                         ObjectMapper objectMapper,
                         BotIdentity botIdentity) {
        this(scmPort, trackerPort, rulesLoader, promptPipeline, new RiskScorer(),
                new ConventionChecker(), objectMapper, botIdentity,
                new UseCaseFailureNotifier(scmPort, new GuardrailsService((p, t, c) -> {}), botIdentity),
                new PromptInjectionGuard((p, t, c) -> {}));
    }

    @Autowired
    public ReviewService(ScmPort scmPort,
                         TrackerPort trackerPort,
                         RulesLoaderService rulesLoader,
                         PromptPipeline promptPipeline,
                         ObjectMapper objectMapper,
                         BotIdentity botIdentity,
                         UseCaseFailureNotifier failureNotifier,
                         PromptInjectionGuard injectionGuard) {
        this(scmPort, trackerPort, rulesLoader, promptPipeline, new RiskScorer(),
                new ConventionChecker(), objectMapper, botIdentity, failureNotifier, injectionGuard);
    }

    public ReviewService(ScmPort scmPort,
                         TrackerPort trackerPort,
                         RulesLoaderService rulesLoader,
                         PromptPipeline promptPipeline,
                         RiskScorer riskScorer,
                         ConventionChecker conventionChecker,
                         ObjectMapper objectMapper,
                         BotIdentity botIdentity) {
        this(scmPort, trackerPort, rulesLoader, promptPipeline, riskScorer,
                conventionChecker, objectMapper, botIdentity,
                new UseCaseFailureNotifier(scmPort, new GuardrailsService((p, t, c) -> {}), botIdentity),
                new PromptInjectionGuard((p, t, c) -> {}));
    }

    public ReviewService(ScmPort scmPort,
                         TrackerPort trackerPort,
                         RulesLoaderService rulesLoader,
                         PromptPipeline promptPipeline,
                         RiskScorer riskScorer,
                         ConventionChecker conventionChecker,
                         ObjectMapper objectMapper,
                         BotIdentity botIdentity,
                         UseCaseFailureNotifier failureNotifier,
                         PromptInjectionGuard injectionGuard) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.trackerPort = Objects.requireNonNull(trackerPort, "trackerPort must not be null");
        this.rulesLoader = Objects.requireNonNull(rulesLoader, "rulesLoader must not be null");
        this.promptPipeline = Objects.requireNonNull(promptPipeline, "promptPipeline must not be null");
        this.riskScorer = Objects.requireNonNull(riskScorer, "riskScorer must not be null");
        this.conventionChecker = Objects.requireNonNull(conventionChecker, "conventionChecker must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.botIdentity = Objects.requireNonNull(botIdentity, "botIdentity must not be null");
        this.failureNotifier = Objects.requireNonNull(failureNotifier, "failureNotifier must not be null");
        this.injectionGuard = Objects.requireNonNull(injectionGuard, "injectionGuard must not be null");
    }

    @Override
    public UseCaseType useCase() {
        return UseCaseType.MR_REVIEW;
    }

    @Override
    public RunStatus handle(WebhookTask task) {
        Objects.requireNonNull(task, "task must not be null");
        if (task.useCase() != UseCaseType.MR_REVIEW) {
            throw new IllegalArgumentException("ReviewService cannot handle " + task.useCase());
        }
        try {
            return doHandle(task);
        } catch (RuntimeException exception) {
            failureNotifier.notifyMergeRequestFailure(
                    task.projectId(), task.targetIid(), "complete the merge request review", exception);
            throw exception;
        }
    }

    private RunStatus doHandle(WebhookTask task) {

        MergeRequestDetails mr = scmPort.getMergeRequest(task.projectId(), task.targetIid());
        List<DiffFile> allDiffs = scmPort.getMergeRequestDiffs(task.projectId(), task.targetIid());
        RepositoryContext context = rulesLoader.load(task.projectId());
        RepositoryRules rules = context.rules();
        if (!rules.enabledUseCases().mrReview()) {
            LOGGER.info("MR review skipped (disabled in repository rules): projectId={}, mr=!{}",
                    task.projectId(), task.targetIid());
            return RunStatus.SKIPPED;
        }
        if (mr.draft() && rules.review().skipDraftMrs()) {
            LOGGER.info("MR review skipped (draft MR): projectId={}, mr=!{}",
                    task.projectId(), task.targetIid());
            return RunStatus.SKIPPED;
        }

        List<DiffFile> diffs = allDiffs.stream()
                .filter(diff -> !isExcluded(diff, rules.review().excludedPaths()))
                .toList();

        RiskLevel risk = riskScorer.score(
                rules.riskRules().highRiskPaths(),
                rules.riskRules().mediumRiskPaths(),
                rules.riskRules().highRiskLineThreshold(),
                rules.riskRules().mediumRiskLineThreshold(),
                diffs);
        String riskLabel = "risk::" + risk.name().toLowerCase(Locale.ROOT);
        List<String> existingRiskLabels = mr.labels() == null ? List.of() : mr.labels().stream()
                .filter(label -> label != null
                        && label.toLowerCase(Locale.ROOT).startsWith("risk::")
                        && !riskLabel.equalsIgnoreCase(label))
                .toList();
        scmPort.updateMergeRequest(task.projectId(), task.targetIid(), mr.description(),
                List.of(riskLabel), existingRiskLabels);
        LOGGER.info("MR review started: projectId={}, mr=!{}, diffFiles={}, risk={}",
                task.projectId(), task.targetIid(), diffs.size(), risk);

        String acceptanceCriteria = injectionGuard.neutralize(
                combineCriteria(syncTrackerAndGetAcceptance(task, mr),
                        linkedIssueCriteria(task, mr, rules.triage().acceptanceCriteriaHeading())),
                task.projectId());
        String evidence = buildEvidence(diffs, allDiffs.size() - diffs.size());
        String title = injectionGuard.neutralize(mr.title(), task.projectId());
        boolean summaryUpdated = addOrRefreshSummary(task, mr, title, diffs, context, acceptanceCriteria);

        List<ConventionChecker.ForbiddenImport> forbiddenImports = rules.conventions().forbiddenImports()
                .stream()
                .map(forbidden -> new ConventionChecker.ForbiddenImport(
                        forbidden.pattern(), forbidden.reason()))
                .toList();
        List<ConventionChecker.Violation> conventionViolations = conventionChecker.findViolations(
                diffs, forbiddenImports);
        Set<String> alreadyPosted = existingCommentKeys(task);
        int conventionComments = 0;
        for (ConventionChecker.Violation violation : conventionViolations) {
            String body = botIdentity.name() + " convention violation: `" + violation.pattern() + "`\n\n"
                    + violation.reason();
            if (postInline(task, mr, alreadyPosted, violation.filePath(), violation.newLine(), body)) {
                conventionComments++;
            }
        }

        int aiComments = 0;
        boolean aiReviewSkipped = diffs.isEmpty()
                || allFilesMatchSkipPatterns(diffs, rules.review().skipAiReviewIfOnlyPaths());
        if (!aiReviewSkipped) {
            ModelResponse response = promptPipeline.complete(new PromptInput(
                    UseCaseType.MR_REVIEW,
                    reviewInstructions(rules.review().maxInlineComments()),
                    "merge_request_diff",
                    buildReviewContent(title, diffs, acceptanceCriteria, evidence),
                    task.projectId(),
                    context.agentsMd(),
                    true,
                    2048,
                    0.1,
                    "review-standard"));
            aiComments = postReviewFindings(task, mr, diffs, rules.review(), response.content(), alreadyPosted);
        }
        LOGGER.info("MR review completed: projectId={}, mr=!{}, summaryUpdated={}, conventionComments={}, aiComments={}, aiReviewSkipped={}",
                task.projectId(), task.targetIid(), summaryUpdated, conventionComments,
                aiComments, aiReviewSkipped);
        return RunStatus.COMPLETED;
    }

    private static String commentKey(String filePath, String body) {
        return (filePath == null ? "" : filePath.replace('\\', '/')) + "\n"
                + (body == null ? "" : body.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT));
    }

    /** Inline comments already on the merge request, so a new push does not post them again. */
    private Set<String> existingCommentKeys(WebhookTask task) {
        Set<String> keys = new LinkedHashSet<>();
        try {
            for (var thread : scmPort.getMergeRequestDiscussions(task.projectId(), task.targetIid())) {
                if (thread.filePath() != null && !thread.filePath().isBlank()) {
                    keys.add(commentKey(thread.filePath(), thread.body()));
                }
            }
        } catch (RuntimeException exception) {
            LOGGER.warn("Existing comments unavailable, duplicates are possible: projectId={}, mr=!{}",
                    task.projectId(), task.targetIid());
        }
        return keys;
    }

    /** Posts one inline comment unless it exists; a comment GitLab refuses does not stop the others. */
    private boolean postInline(WebhookTask task, MergeRequestDetails mr, Set<String> alreadyPosted,
                               String filePath, int newLine, String body) {
        if (!alreadyPosted.add(commentKey(filePath, body))) {
            return false;
        }
        try {
            scmPort.postInlineDiffComment(task.projectId(), task.targetIid(), mr.headSha(), mr.baseSha(),
                    startSha(mr), filePath, newLine, body);
            return true;
        } catch (RuntimeException exception) {
            LOGGER.warn("Inline comment could not be posted, continuing: projectId={}, mr=!{}, file={}, line={}, "
                    + "reason={}", task.projectId(), task.targetIid(), filePath, newLine, exception.getMessage());
            return false;
        }
    }

    private String syncTrackerAndGetAcceptance(WebhookTask task, MergeRequestDetails mr) {
        if (!trackerPort.isEnabled()) {
            return "";
        }
        String key = null;
        key = firstKey(mr.sourceBranch(), mr.title());
        if (key == null) {
            for (String commit : scmPort.getMergeRequestCommitMessages(task.projectId(), task.targetIid())) {
                key = trackerPort.extractWorkItemKey(commit).orElse(null);
                if (key != null) {
                    break;
                }
            }
        }
        if (key == null) {
            return "";
        }
        String workItemKey = key;
        var workItem = trackerPort.findWorkItemByKey(workItemKey);
        workItem.ifPresent(found -> trackerPort.linkMergeRequest(workItemKey, mr.webUrl(), mr.title()));
        return workItem.map(found -> valueOrEmpty(found.acceptanceCriteria())).orElse("");
    }

    private static final Pattern CLOSING_REFERENCE = Pattern.compile(
            "(?i)\\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)\\s+#(\\d+)");
    private static final int MAX_DIFF_CHARS = 12_000;
    private static final int MAX_REVIEW_CHARS = 60_000;
    private static final int MAX_LINKED_ISSUES = 3;
    private static final int MAX_LINKED_CRITERIA_CHARS = 3000;

    /** Acceptance criteria of GitLab issues the MR closes ("Closes #12"); best effort, never fails the review. */
    private String linkedIssueCriteria(WebhookTask task, MergeRequestDetails mr, String heading) {
        Set<String> iids = new LinkedHashSet<>();
        for (String text : new String[] {mr.title(), mr.description()}) {
            if (text == null) {
                continue;
            }
            Matcher matcher = CLOSING_REFERENCE.matcher(text);
            while (matcher.find() && iids.size() < MAX_LINKED_ISSUES) {
                iids.add(matcher.group(1));
            }
        }
        StringBuilder criteria = new StringBuilder();
        for (String iid : iids) {
            try {
                var issue = scmPort.getIssue(task.projectId(), iid);
                String text = acceptanceSection(valueOrEmpty(issue.description()), heading);
                if (text.isBlank()) {
                    text = valueOrEmpty(issue.description()).trim();
                }
                if (text.length() > MAX_LINKED_CRITERIA_CHARS) {
                    text = text.substring(0, MAX_LINKED_CRITERIA_CHARS);
                }
                if (!text.isBlank()) {
                    criteria.append("Issue #").append(iid).append(": ").append(valueOrEmpty(issue.title()))
                            .append('\n').append(text).append("\n\n");
                }
            } catch (RuntimeException exception) {
                LOGGER.warn("Linked issue #{} unavailable for MR review: projectId={}, mr=!{}",
                        iid, task.projectId(), task.targetIid());
            }
        }
        return criteria.toString().trim();
    }

    private static String acceptanceSection(String description, String heading) {
        if (heading == null || heading.isBlank()) {
            return "";
        }
        int start = description.toLowerCase(Locale.ROOT).indexOf(heading.toLowerCase(Locale.ROOT));
        if (start < 0) {
            return "";
        }
        int contentStart = start + heading.length();
        Matcher next = Pattern.compile("(?m)^#{1,6}\\s+").matcher(description);
        return (next.find(contentStart)
                ? description.substring(contentStart, next.start())
                : description.substring(contentStart)).trim();
    }

    private static String combineCriteria(String tracker, String linkedIssues) {
        if (tracker == null || tracker.isBlank()) {
            return valueOrEmpty(linkedIssues);
        }
        if (linkedIssues == null || linkedIssues.isBlank()) {
            return tracker;
        }
        return tracker + "\n\n" + linkedIssues;
    }

    /** Deterministic facts about the change that a reviewer can check the criteria against. */
    private static String buildEvidence(List<DiffFile> diffs, int excludedFiles) {
        List<String> tests = diffs.stream().map(ReviewService::filePath)
                .filter(path -> path.matches("(?i).*(^|/)(test|tests|__tests__)/.*|.*(Test|Tests|IT|Spec)\\.[a-z]+$|.*\\.(test|spec)\\.[a-z]+$"))
                .toList();
        int additions = diffs.stream().mapToInt(diffFile -> diffFile.additions()).sum();
        int deletions = diffs.stream().mapToInt(diffFile -> diffFile.deletions()).sum();
        StringBuilder evidence = new StringBuilder();
        evidence.append("Changed files: ").append(diffs.size()).append(" (+").append(additions)
                .append(" -").append(deletions).append("), excluded from review: ").append(excludedFiles).append('\n');
        evidence.append(tests.isEmpty()
                ? "Test files changed: none\n"
                : "Test files changed: " + String.join(", ", tests) + "\n");
        return evidence.toString();
    }

    private String firstKey(String... texts) {
        for (String text : texts) {
            var result = trackerPort.extractWorkItemKey(text);
            if (result.isPresent()) {
                return result.orElseThrow();
            }
        }
        return null;
    }

    /** The evidence block is reported as is; the summary model must not see it, restate it or contradict it. */
    private String withoutEvidenceBlock(String description) {
        String marker = botIdentity.marker("evidence");
        String closing = marker.replace("<!-- ", "<!-- /");
        return Pattern.compile(Pattern.quote(marker) + ".*?" + Pattern.quote(closing), Pattern.DOTALL)
                .matcher(description).replaceAll("").strip();
    }

    private boolean addOrRefreshSummary(WebhookTask task,
                                        MergeRequestDetails mr,
                                        String title,
                                        List<DiffFile> diffs,
                                        RepositoryContext context,
                                        String acceptanceCriteria) {
        String description = valueOrEmpty(mr.description());
        String summaryMarker = botIdentity.marker("summary");
        if (!description.isBlank() && description.contains(summaryMarker)) {
            return false;
        }
        ModelResponse response;
        try {
            response = promptPipeline.complete(new PromptInput(
                UseCaseType.MR_REVIEW,
                "Generate a concise merge request summary with exactly these sections: What, Why, Risks. "
                        + "Do not write about tests, checks, cost or run time: the merge request's "
                        + "evidence block reports those from CI.",
                "merge_request_summary",
                buildSummaryContent(title, injectionGuard.neutralize(withoutEvidenceBlock(description),
                                task.projectId()),
                        diffs, acceptanceCriteria),
                task.projectId(),
                context.agentsMd(),
                false,
                700,
                0.2,
                "summary"));
        } catch (com.willow.domain.model.ModelOutputRejectedException exception) {
            // An answer cut off at the output limit is not posted; without the marker the next push tries again.
            LOGGER.warn("MR summary skipped: projectId={}, mr=!{}, reason={}",
                    task.projectId(), task.targetIid(), exception.getMessage());
            return false;
        }
        String summary = valueOrEmpty(response.content()).trim();
        if (summary.isEmpty()) {
            throw new IllegalArgumentException("Summary model returned an empty response");
        }
        String separator = description.isBlank() ? "" : "\n\n";
        String newDescription = description + separator + summary + "\n\n"
                + botIdentity.marker("summary");
        scmPort.updateMergeRequest(task.projectId(), task.targetIid(), newDescription, List.of(), List.of());
        return true;
    }

    private int postReviewFindings(WebhookTask task,
                                   MergeRequestDetails mr,
                                   List<DiffFile> diffs,
                                   RepositoryRules.Review review,
                                   String content,
                                   Set<String> alreadyPosted) {
        if (review.maxInlineComments() <= 0) {
            return 0;
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Review model returned an empty response");
        }
        try {
            String trimmed = content.strip();
            int arrayStart = trimmed.indexOf('[');
            int objectStart = trimmed.indexOf('{');
            JsonNode root = arrayStart >= 0 && (objectStart < 0 || arrayStart < objectStart)
                    && trimmed.lastIndexOf(']') > arrayStart
                    ? objectMapper.readTree(trimmed.substring(arrayStart, trimmed.lastIndexOf(']') + 1))
                    : ModelJson.parse(objectMapper, content);
            JsonNode findings = root.isArray() ? root : root.path("findings");
            if (!findings.isArray()) {
                throw new IllegalArgumentException("Review model response must contain a findings JSON array");
            }
            Set<String> allowedFiles = new LinkedHashSet<>();
            for (DiffFile diff : diffs) {
                allowedFiles.add(diff.newPath() == null ? diff.oldPath() : diff.newPath());
            }
            Set<String> postedFindingKeys = new LinkedHashSet<>();
            int posted = 0;
            for (JsonNode finding : findings) {
                if (finding == null || !finding.isObject()) {
                    throw new IllegalArgumentException("Review findings must be JSON objects");
                }
                double confidence = finding.path("confidence").isNumber()
                        ? finding.path("confidence").doubleValue() : 0.0;
                String severity = textValue(finding, "severity");
                if (confidence < review.minCommentConfidence()
                        || (!"WARN".equals(severity) && !"BUG".equals(severity))) {
                    continue;
                }
                String filePath = textValue(finding, "filePath");
                int newLine = finding.path("newLine").isInt() ? finding.path("newLine").intValue() : 0;
                String comment = textValue(finding, "comment");
                if (filePath == null || filePath.isBlank() || newLine < 1
                        || comment == null || comment.isBlank()
                        || !allowedFiles.contains(filePath)
                        || !conventionChecker.containsAddedLine(diffs, filePath, newLine)) {
                    continue;
                }
                if (!postedFindingKeys.add(commentKey(filePath, comment))) {
                    continue;
                }
                if (postInline(task, mr, alreadyPosted, filePath, newLine, comment)
                        && ++posted >= review.maxInlineComments()) {
                    break;
                }
            }
            return posted;
        } catch (IOException exception) {
            throw new IllegalArgumentException("Review model returned invalid JSON", exception);
        }
    }

    private static String textValue(JsonNode json, String field) {
        JsonNode value = json.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static boolean isExcluded(DiffFile diff, List<String> patterns) {
        String path = diff.newPath() != null && !diff.newPath().isBlank()
                ? diff.newPath() : diff.oldPath();
        return path != null && RiskScorer.matchesAny(patterns,
                path.replace('\\', '/').replaceAll("^/+", ""));
    }

    private static boolean allFilesMatchSkipPatterns(List<DiffFile> diffs, List<String> patterns) {
        if (diffs.isEmpty()) {
            return true;
        }
        return diffs.stream().allMatch(diff -> {
            String path = diff.newPath() != null && !diff.newPath().isBlank()
                    ? diff.newPath() : diff.oldPath();
            return path != null && RiskScorer.matchesAny(patterns, path);
        });
    }

    private static String buildSummaryContent(String title,
                                               String description,
                                               List<DiffFile> diffs,
                                               String acceptanceCriteria) {
        StringBuilder content = new StringBuilder();
        content.append("Title: ").append(title).append('\n');
        content.append("Description: ").append(description).append('\n');
        content.append("Acceptance criteria:\n").append(valueOrEmpty(acceptanceCriteria)).append('\n');
        content.append("Changed files:\n");
        for (DiffFile diff : diffs) {
            content.append("- ").append(valueOrEmpty(diff.newPath())).append('\n');
        }
        return content.toString();
    }

    private static String buildReviewContent(String title,
                                              List<DiffFile> diffs,
                                              String acceptanceCriteria,
                                              String evidence) {
        StringBuilder content = new StringBuilder();
        content.append("Merge request: ").append(title).append('\n');
        content.append("Acceptance criteria:\n").append(valueOrEmpty(acceptanceCriteria)).append('\n');
        content.append("Evidence:\n").append(valueOrEmpty(evidence)).append('\n');
        for (DiffFile diff : diffs) {
            content.append("\n<diff file=\"").append(escapeAttribute(filePath(diff))).append("\">\n")
                    .append(FixPrompts.clip(numberedUnifiedDiff(diff.unifiedDiff()), MAX_DIFF_CHARS))
                    .append("\n</diff>");
            if (content.length() > MAX_REVIEW_CHARS) {
                content.append("\n[remaining files omitted: the merge request is too large for one review]");
                break;
            }
        }
        return content.toString();
    }

    private static String numberedUnifiedDiff(String unifiedDiff) {
        if (unifiedDiff == null || unifiedDiff.isBlank()) {
            return "";
        }
        StringBuilder numbered = new StringBuilder();
        int newLine = -1;
        Pattern hunkPattern = Pattern.compile("^@@[^@]*\\+(\\d+)(?:,\\d+)?[^@]*@@.*$");
        for (String line : unifiedDiff.split("\\r?\\n", -1)) {
            Matcher hunk = hunkPattern.matcher(line);
            if (hunk.matches()) {
                newLine = Integer.parseInt(hunk.group(1));
                numbered.append(line);
            } else if (newLine > 0 && line.startsWith("+")) {
                numbered.append("+ [new line ").append(newLine++).append("] ")
                        .append(line.substring(1));
            } else if (newLine > 0 && line.startsWith(" ")) {
                numbered.append("  [new line ").append(newLine++).append("] ")
                        .append(line.substring(1));
            } else if (newLine > 0 && line.startsWith("-")) {
                numbered.append("- [removed] ").append(line.substring(1));
            } else {
                numbered.append(line);
            }
            numbered.append('\n');
        }
        return numbered.toString().stripTrailing();
    }

    private static String filePath(DiffFile diff) {
        return diff.newPath() != null && !diff.newPath().isBlank()
                ? diff.newPath() : valueOrEmpty(diff.oldPath());
    }

    private static String escapeAttribute(String value) {
        return value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }

    private static String reviewInstructions(int maxComments) {
        return """
                Review only the supplied merge request diffs. Return only a JSON object with a "findings" array.
                Each finding must contain filePath, newLine, severity (WARN or BUG), confidence (0.0 to 1.0),
                and comment. The diff lines are annotated with absolute "[new line N]" markers; set newLine
                to the exact N on the added line that the comment discusses. Never estimate or offset line numbers.
                Focus on concrete bugs, security issues, and acceptance-criteria gaps: check each listed
                criterion against the diff and the evidence (for example, behaviour changed without any test
                file changed), and comment on the line where a criterion is violated or left unmet.
                Do not claim a criterion is unmet when the diff simply does not show the relevant code.
                Do not repeat style-only comments or findings already proven wrong by the diff.
                Maximum %d findings may be returned.
                """.formatted(Math.max(0, maxComments));
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String startSha(MergeRequestDetails mr) {
        return mr.startSha() == null || mr.startSha().isBlank() ? mr.baseSha() : mr.startSha();
    }
}
