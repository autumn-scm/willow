package com.willow.application.usecase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.port.out.PipelineFixAttemptPort;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.EvidenceService;
import com.willow.application.service.GuardrailsService;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.PromptInjectionGuard;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.UseCaseFailureNotifier;
import com.willow.application.service.WebhookTask;
import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.DiffFile;
import com.willow.domain.model.DiscussionThread;
import com.willow.domain.model.EditBlock;
import com.willow.domain.model.FileChange;
import com.willow.domain.model.IssueDetails;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.ModelOutputRejectedException;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.service.ConventionChecker;
import com.willow.domain.service.EditBlockApplier;
import com.willow.domain.service.RiskScorer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class FixerService {

    private static final Logger LOGGER = LoggerFactory.getLogger(FixerService.class);
    private static final String PATCH_RESPONSE_CONTRACT = """
            Return only one JSON object with a non-empty "changes" array, "commitMessage", and either
            "mrSummary" or "explanation". Each change has "filePath" and "action".
            The action must be exactly CREATE, UPDATE, or DELETE. Use UPDATE to modify an existing file;
            do not use MODIFY. CREATE requires string "content" with the whole new file. UPDATE requires
            "edits": a list of {"search": "...", "replace": "..."} objects. Each "search" is text copied
            exactly from the current file that occurs there exactly once (include enough surrounding lines
            to be unique); it is replaced by "replace". Do not resend a whole existing file. DELETE needs
            no content. Do not return markdown fences or explanatory prose outside the JSON object.
            """.strip();
    private static final String STEP_RESPONSE_CONTRACT = """
            Return only one JSON object with a "changes" array. Each change has "filePath" and
            "action", and the action must match the plan: CREATE, UPDATE, or DELETE. CREATE requires string
            "content" with the whole new file. UPDATE requires "edits": a list of
            {"search": "...", "replace": "..."} objects applied in order. Each "search" is text copied exactly
            from the current file that occurs there exactly once; it is replaced by "replace". Keep each
            "search" short: one to four consecutive lines, copied character for character. Never abbreviate
            it with "..." or skip lines inside it. To ADD code (a method, endpoint, field, import or test),
            do not use "search": give {"insertAfter": "<one existing line, copied exactly>", "insert": "<the
            new lines>"} or {"insertBefore": "...", "insert": "..."}; the new lines are added next to that line
            and nothing else changes. The anchor must occur only once: "@Test", "}" or an annotation alone is
            not unique. To add a method or test at the end of a class, give {"insertAtEnd": true, "insert":
            "<the new lines>"}; it needs no anchor. Never resend a whole existing file. DELETE needs no content.
            Inside JSON strings, escape every double quote as \\" and every line break as \\n.
            Change only the files assigned to this step. If an assigned file already does what the plan needs,
            do not invent an edit: list it under "unchanged" as {"filePath": "...", "reason": "..."} instead.
            Every assigned file must appear either in "changes" or in "unchanged". Do not return markdown
            fences or prose outside the JSON object.
            """.strip();
    private static final int REPOSITORY_LISTING_CAP = 3_000;
    private static final int MAX_DIGEST_CHARS = 1_500;
    private static final int MAX_BRIEF_CHARS = 8_000;
    private static final int MAX_UNCHANGED_REASON_CHARS = 300;
    private static final int MAX_TITLE_CHARS = 200;
    /** Budget share of one completeness check, and the share kept back for it while completing. */
    private static final double REVIEW_BUDGET_SHARE = 0.15;
    private static final int MAX_PRIOR_DIFF_CHARS = 6_000;
    /** A completion round starts only if at least this share of the run's budget is left. */
    private static final double MIN_COMPLETION_BUDGET_SHARE = 0.15;
    private static final Pattern FILE_REFERENCE = Pattern.compile(
            "(?<![\\w./-])(?:[\\w.-]+/)*[\\w.-]+\\.(?:java|kt|kts|xml|yml|yaml|properties|py|js|ts|go|rs)(?![\\w.-])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DECLARED_TYPE = Pattern.compile(
            "\\b(?:class|interface|record|enum)\\s+([A-Z][A-Za-z0-9_]*)");
    private static final Pattern REFERENCED_TYPE = Pattern.compile(
            "`([A-Z][A-Za-z0-9_$]*)`|\\b([A-Z][A-Za-z0-9_$]*(?:Service|Controller|Repository|Adapter|"
                    + "Client|Manager|Handler|Factory|Builder|Parser|Config|Configuration|Validator|"
                    + "Resolver|Provider|Model|Entity|Dto|DTO))\\b");
    private static final DateTimeFormatter BRANCH_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .withZone(ZoneOffset.UTC);

    private final ScmPort scmPort;
    private final RulesLoaderService rulesLoader;
    private final PromptPipeline promptPipeline;
    private final GuardrailsService guardrails;
    private final PipelineFixAttemptPort pipelineFixAttemptPort;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final BotIdentity botIdentity;
    private final UseCaseFailureNotifier failureNotifier;
    private final PromptInjectionGuard injectionGuard;
    private final FixerProperties settings;
    private final FixPlanner planner;
    private final ConventionChecker conventionChecker = new ConventionChecker();
    private final EvidenceService evidence;

    @Autowired
    public FixerService(ScmPort scmPort,
                        RulesLoaderService rulesLoader,
                        PromptPipeline promptPipeline,
                        GuardrailsService guardrails,
                        PipelineFixAttemptPort pipelineFixAttemptPort,
                        ObjectMapper objectMapper,
                        BotIdentity botIdentity,
                        UseCaseFailureNotifier failureNotifier,
                        PromptInjectionGuard injectionGuard,
                        FixerProperties settings) {
        this(scmPort, rulesLoader, promptPipeline, guardrails, pipelineFixAttemptPort, objectMapper,
                botIdentity, failureNotifier, injectionGuard, settings, Clock.systemUTC());
    }

    public FixerService(ScmPort scmPort,
                        RulesLoaderService rulesLoader,
                        PromptPipeline promptPipeline,
                        GuardrailsService guardrails,
                        PipelineFixAttemptPort pipelineFixAttemptPort,
                        ObjectMapper objectMapper,
                        BotIdentity botIdentity,
                        int maxContextFiles) {
        this(scmPort, rulesLoader, promptPipeline, guardrails, pipelineFixAttemptPort, objectMapper,
                botIdentity, new UseCaseFailureNotifier(scmPort, guardrails, botIdentity),
                new PromptInjectionGuard((p, t, c) -> {}), FixerProperties.defaults().withMaxContextFiles(maxContextFiles),
                Clock.systemUTC());
    }

    FixerService(ScmPort scmPort,
                 RulesLoaderService rulesLoader,
                 PromptPipeline promptPipeline,
                 GuardrailsService guardrails,
                 PipelineFixAttemptPort pipelineFixAttemptPort,
                 ObjectMapper objectMapper,
                 BotIdentity botIdentity,
                 int maxContextFiles,
                 Clock clock) {
        this(scmPort, rulesLoader, promptPipeline, guardrails, pipelineFixAttemptPort, objectMapper,
                botIdentity, new UseCaseFailureNotifier(scmPort, guardrails, botIdentity),
                new PromptInjectionGuard((p, t, c) -> {}), FixerProperties.defaults().withMaxContextFiles(maxContextFiles),
                clock);
    }

    FixerService(ScmPort scmPort,
                 RulesLoaderService rulesLoader,
                 PromptPipeline promptPipeline,
                 GuardrailsService guardrails,
                 PipelineFixAttemptPort pipelineFixAttemptPort,
                 ObjectMapper objectMapper,
                 BotIdentity botIdentity,
                 UseCaseFailureNotifier failureNotifier,
                 PromptInjectionGuard injectionGuard,
                 FixerProperties settings,
                 Clock clock) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.rulesLoader = Objects.requireNonNull(rulesLoader, "rulesLoader must not be null");
        this.promptPipeline = Objects.requireNonNull(promptPipeline, "promptPipeline must not be null");
        this.guardrails = Objects.requireNonNull(guardrails, "guardrails must not be null");
        this.pipelineFixAttemptPort = Objects.requireNonNull(
                pipelineFixAttemptPort, "pipelineFixAttemptPort must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.botIdentity = Objects.requireNonNull(botIdentity, "botIdentity must not be null");
        this.failureNotifier = Objects.requireNonNull(failureNotifier, "failureNotifier must not be null");
        this.injectionGuard = Objects.requireNonNull(injectionGuard, "injectionGuard must not be null");
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.planner = new FixPlanner(scmPort, promptPipeline, objectMapper, settings);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.evidence = new EvidenceService(scmPort, botIdentity);
    }

    /** Sets the evidence block of a merge request Willow already opened, after Willow committed to it again. */
    private void refreshRunEvidence(String projectId, MergeRequestDetails mr) {
        try {
            scmPort.updateMergeRequest(projectId, mr.iid(), evidence.withRunEvidence(mr.description()),
                    List.of(), List.of());
        } catch (RuntimeException exception) {
            LOGGER.warn("Could not update the evidence block: projectId={}, mr=!{}", projectId, mr.iid(), exception);
        }
    }

    public RunStatus fixIssue(WebhookTask task) {
        requireUseCase(task, UseCaseType.ISSUE_FIX);
        try {
            return doFixIssue(task);
        } catch (RuntimeException exception) {
            failureNotifier.notifyIssueFailure(
                    task.projectId(), task.targetIid(), "generate a fix for this issue", exception);
            throw exception;
        }
    }

    private RunStatus doFixIssue(WebhookTask task) {
        IssueDetails issue = scmPort.getIssue(task.projectId(), task.targetIid());
        RepositoryContext context = rulesLoader.load(task.projectId());
        RepositoryRules rules = context.rules();
        if (!rules.enabledUseCases().issueFix()) {
            LOGGER.info("Issue fix skipped (disabled in repository rules): projectId={}, issue=#{}",
                    task.projectId(), task.targetIid());
            return RunStatus.SKIPPED;
        }
        String readyLabel = botIdentity.label("ready");
        if (issue.labels().stream().noneMatch(label -> readyLabel.equalsIgnoreCase(label))
                || "closed".equalsIgnoreCase(valueOrEmpty(issue.state()))) {
            LOGGER.info("Issue fix skipped (missing ready label or closed): projectId={}, issue=#{}, state={}",
                    task.projectId(), task.targetIid(), issue.state());
            return RunStatus.SKIPPED;
        }
        if (scmPort.hasOpenIssueFixMergeRequest(task.projectId(),
                botIdentity.branch("issue-" + issue.iid() + "-"))) {
            LOGGER.info("Issue fix skipped (open fix MR already exists): projectId={}, issue=#{}",
                    task.projectId(), task.targetIid());
            return RunStatus.SKIPPED;
        }

        String title = injectionGuard.neutralize(issue.title(), task.projectId());
        String description = injectionGuard.neutralize(issue.description(), task.projectId());
        String issueText = title + "\n" + description;
        String acceptanceCriteria = acceptanceCriteria(description,
                rules.triage().acceptanceCriteriaHeading());
        String issueBrief = "Issue #" + issue.iid() + ": " + title
                + "\nDescription:\n" + description
                + "\nAcceptance criteria:\n" + acceptanceCriteria;
        Map<String, String> seedFiles = loadRelevantFiles(
                task.projectId(), context.defaultBranch(), issueText + "\n" + acceptanceCriteria);

        FixPlan plan = planFix(task.projectId(), context.defaultBranch(), context, issueBrief, title, seedFiles);
        if (plan.files().size() > settings.maxFilesPerFix()) {
            return requestSplit(task, issue, plan, readyLabel);
        }
        FixPatch patch = implementPlan(task.projectId(), context.defaultBranch(), context, issueBrief, issueBrief,
                plan, "").patch();
        validatePatch(patch, rules, rules.review().excludedPaths(), task.projectId());

        String branchName = botIdentity.branch("issue-" + issue.iid() + "-"
                + BRANCH_TIMESTAMP.format(clock.instant()));
        scmPort.createBranch(task.projectId(), branchName, context.defaultBranch());
        scmPort.commitChanges(task.projectId(), branchName, patch.commitMessage(), patch.changes());
        String mrDescription = evidence.withRunEvidence("Closes #" + issue.iid() + "\n\n" + patch.mrSummary());
        MergeRequestDetails createdMr = scmPort.createMergeRequest(task.projectId(), branchName,
                context.defaultBranch(), mergeRequestTitle(plan), mrDescription,
                List.of(botIdentity.label("automated")));
        if (createdMr != null) {
            recordProposal(createdMr.iid());
        }
        scmPort.updateIssueLabels(task.projectId(), issue.iid(),
                List.of(botIdentity.label("in-review")), List.of(readyLabel));
        LOGGER.info("Issue fix completed: projectId={}, issue=#{}, branch={}, mr=!{}, filesChanged={}",
                task.projectId(), issue.iid(), branchName,
                createdMr == null ? "?" : createdMr.iid(), patch.changes().size());
        return RunStatus.COMPLETED;
    }

    private FixPlan planFix(String projectId,
                            String ref,
                            RepositoryContext context,
                            String issueBrief,
                            String fallbackSummary,
                            Map<String, String> seedFiles) {
        RunBudgetContext budget = currentBudget();
        if (budget == null) {
            return planner.plan(projectId, ref, context, issueBrief, fallbackSummary, seedFiles);
        }
        double share = settings.planningBudgetShare();
        int tokens = (int) Math.min(budget.remainingTokens(), Math.round(budget.maxTokensPerJob() * share));
        double costEur = Math.min(budget.remainingCostEur(), budget.maxCostEurPerJob() * share);
        try (RunBudgetContext.Slice _ = budget.openSlice("fix planning", tokens, costEur)) {
            return planner.plan(projectId, ref, context, issueBrief, fallbackSummary, seedFiles);
        }
    }

    /** Sends an issue back, with no branch or MR, when its plan is too big for one automated change. */
    private RunStatus requestSplit(WebhookTask task, IssueDetails issue, FixPlan plan, String readyLabel) {
        StringBuilder comment = new StringBuilder(botIdentity.name())
                .append(" planned a fix for this issue and it would change ").append(plan.files().size())
                .append(" files. That is more than the limit of ").append(settings.maxFilesPerFix())
                .append(" files for one automated change, so no branch or merge request was created.\n\n")
                .append("Please split the issue into smaller issues (for example one for each group below) ")
                .append("and add the `").append(readyLabel).append("` label to each of them.\n\n")
                .append("Planned files:\n");
        for (List<FixPlan.PlannedFile> step : plan.steps()) {
            String module = step.getFirst().module();
            comment.append("- ").append(module == null || module.isBlank() ? "Single file" : module.replace('`', '\''))
                    .append(": ")
                    .append(step.stream()
                            .map(file -> "`" + file.path().replace('`', '\'') + "` (" + file.action() + ")")
                            .collect(java.util.stream.Collectors.joining(", ")))
                    .append('\n');
        }
        scmPort.postIssueComment(task.projectId(), issue.iid(),
                guardrails.redact(comment.toString(), task.projectId()));
        scmPort.updateIssueLabels(task.projectId(), issue.iid(),
                List.of(botIdentity.label("needs-split")), List.of(readyLabel));
        LOGGER.info("Issue fix skipped (plan too large): projectId={}, issue=#{}, plannedFiles={}, limit={}",
                task.projectId(), issue.iid(), plan.files().size(), settings.maxFilesPerFix());
        return RunStatus.SKIPPED;
    }

    /**
     * Generates the plan, then checks the result against the issue and generates what is still missing, up to
     * {@code max-completion-rounds} times. What the last check still finds missing is listed in the MR.
     *
     * @param priorChanges what the branch already changes before this run (a merge request's diff), shown to the
     *                     completeness check so it judges the whole result; empty for a new fix
     * @param checkBrief what the completeness check judges the result against: the issue and the human request,
     *                   without the bot's own earlier list of missing items, so a guess from an earlier check
     *                   cannot become a requirement
     */
    private Implemented implementPlan(String projectId, String ref, RepositoryContext context, String issueBrief,
                                      String checkBrief, FixPlan plan, String priorChanges) {
        boolean checkCompleteness = settings.maxCompletionRounds() > 0;
        Generated first = generateSteps(projectId, context, issueBrief, plan, plan.knownContents(), List.of(),
                checkCompleteness ? settings.completionBudgetShare() : 0.0);
        Map<String, StepChange> changes = new LinkedHashMap<>();
        Map<String, String> unchanged = new LinkedHashMap<>();
        Map<String, String> failed = new LinkedHashMap<>();
        Map<String, Set<String>> instructions = new LinkedHashMap<>();
        Map<String, String> original = new HashMap<>(plan.knownContents());
        plan.files().forEach(file -> addInstruction(instructions, file));
        merge(first, changes, unchanged, failed);
        List<String> missing = new ArrayList<>(checkCompleteness
                ? completeFix(projectId, ref, context, issueBrief, checkBrief, plan, priorChanges, changes, unchanged,
                failed, instructions, original)
                : List.of());
        if (changes.isEmpty()) {
            if (!failed.isEmpty()) {
                throw new ModelOutputRejectedException("No file could be changed: " + String.join("; ",
                        failed.entrySet().stream().map(entry -> entry.getKey() + ": " + entry.getValue()).toList()));
            }
            throw new ModelOutputRejectedException("The fix changes no file: every planned file was reported as "
                    + "needing no change (" + String.join("; ", unchanged.entrySet().stream()
                    .map(entry -> entry.getKey() + ": " + entry.getValue()).toList()) + ")");
        }
        // A file whose step failed is a gap, unless the completeness check found the fix complete without it.
        boolean checkedComplete = checkCompleteness && missing.isEmpty();
        failed.forEach((path, reason) -> {
            if (checkedComplete) {
                unchanged.putIfAbsent(path, "not changed; the generated edits were rejected (" + reason + ")");
            } else {
                missing.add(oneLine("`" + path + "`: no valid change could be generated (" + reason + ")"));
            }
        });
        List<FileChange> fileChanges = changes.values().stream().map(stepChange -> stepChange.change()).toList();
        // The description lists what is committed, not what was planned, so it cannot claim a file that is not there.
        StringBuilder summary = new StringBuilder(plan.summary()).append("\n\nChanges:");
        for (FileChange change : fileChanges) {
            summary.append("\n- `").append(change.filePath()).append("` (").append(change.action()).append(')');
            Set<String> fileInstructions = instructions.get(change.filePath());
            if (fileInstructions != null && !fileInstructions.isEmpty()) {
                summary.append(": ").append(String.join("; ", fileInstructions));
            }
        }
        if (!unchanged.isEmpty()) {
            summary.append("\n\nLeft unchanged:");
            unchanged.forEach((path, reason) -> summary.append("\n- `").append(path).append("`: ").append(reason));
        }
        if (!missing.isEmpty()) {
            summary.append("\n\n").append(incompleteIntro());
            missing.forEach(item -> summary.append("\n- ").append(oneLine(item)));
        }
        return new Implemented(new FixPatch(fileChanges, plan.commitMessage(), summary.toString(), "", Map.copyOf(original)),
                missing);
    }

    /** A generated fix, and what the last completeness check still found missing (empty when complete). */
    private record Implemented(FixPatch patch, List<String> missing) {}

    /**
     * Checks the changes against the issue and generates what is missing, until the check finds the fix complete
     * or a limit is reached (rounds, files per fix, budget, or an unusable answer). Returns what is still missing.
     */
    private List<String> completeFix(String projectId,
                                     String ref,
                                     RepositoryContext context,
                                     String issueBrief,
                                     String checkBrief,
                                     FixPlan plan,
                                     String priorChanges,
                                     Map<String, StepChange> changes,
                                     Map<String, String> unchanged,
                                     Map<String, String> failed,
                                     Map<String, Set<String>> instructions,
                                     Map<String, String> original) {
        Set<String> previousMissing = Set.of();
        for (int round = 0; ; round++) {
            Map<String, String> current = currentContents(original, changes);
            FixPlanner.Review review;
            try {
                review = reviewFix(projectId, ref, context, checkBrief, plan, priorChanges, changes, unchanged,
                        failed, original, current);
            } catch (ModelOutputRejectedException | BudgetExceededException exception) {
                rethrowIfRunIsOverBudget(exception);
                LOGGER.warn("Completeness check stopped, publishing the fix as it is: projectId={}, round={}, "
                        + "reason={}", projectId, round + 1, exception.getMessage());
                return List.of(oneLine("The completeness check could not finish (" + exception.getMessage()
                        + "); please compare the changes with the issue yourself."));
            }
            // Files read to check the answer belong to what the fix started from.
            current.forEach((path, text) -> {
                if (!changes.containsKey(path)) {
                    original.putIfAbsent(path, text);
                }
            });
            if (review.complete()) {
                LOGGER.info("Completeness check passed: projectId={}, round={}", projectId, round + 1);
                return List.of();
            }
            List<String> missing = review.missing().isEmpty()
                    ? List.of("The completeness check found the fix incomplete but did not say what is missing.")
                    : review.missing();
            Set<String> touched = new LinkedHashSet<>(changes.keySet());
            review.files().forEach(file -> touched.add(file.path()));
            Set<String> missingNow = normalized(missing);
            boolean repeated = round > 0 && missingNow.equals(previousMissing);
            previousMissing = missingNow;
            String stop = null;
            if (review.files().isEmpty()) {
                stop = "the check named no file to change";
            } else if (repeated) {
                // Another round would ask the same model for the same items again; it rarely ends differently.
                stop = "the check found the same gaps again after they were worked on";
            } else if (round >= settings.maxCompletionRounds()) {
                stop = "completion round limit of " + settings.maxCompletionRounds() + " reached";
            } else if (touched.size() > settings.maxFilesPerFix()) {
                stop = "the fix would change " + touched.size() + " files, over the limit of "
                        + settings.maxFilesPerFix();
            } else if (!enoughBudgetForCompletion()) {
                stop = "not enough run budget left";
            }
            LOGGER.info("Completeness check found the fix incomplete: projectId={}, round={}, missing={}, "
                            + "files={}, next={}", projectId, round + 1, missing.size(),
                    review.files().stream().map(file -> file.path()).toList(),
                    stop == null ? "generate the missing changes" : "stop, " + stop);
            if (stop != null) {
                return missing;
            }
            FixPlan followUp = plan.followUp(review.files(), missing, current);
            Generated more;
            try {
                more = generateSteps(projectId, context, issueBrief, followUp, current,
                        List.copyOf(changes.values()), REVIEW_BUDGET_SHARE);
            } catch (ModelOutputRejectedException | BudgetExceededException exception) {
                rethrowIfRunIsOverBudget(exception);
                LOGGER.warn("Completing the fix stopped, publishing it as it is: projectId={}, round={}, reason={}",
                        projectId, round + 1, exception.getMessage());
                return missing;
            }
            review.files().forEach(file -> addInstruction(instructions, file));
            merge(more, changes, unchanged, failed);
        }
    }

    private FixPlanner.Review reviewFix(String projectId,
                                        String ref,
                                        RepositoryContext context,
                                        String issueBrief,
                                        FixPlan plan,
                                        String priorChanges,
                                        Map<String, StepChange> changes,
                                        Map<String, String> unchanged,
                                        Map<String, String> failed,
                                        Map<String, String> original,
                                        Map<String, String> current) {
        StringBuilder text = new StringBuilder();
        if (!priorChanges.isBlank()) {
            text.append("Already on the merge request branch before this request (diff against its target):\n")
                    .append(priorChanges).append("\nMade now for this request:\n");
        }
        for (StepChange stepChange : changes.values()) {
            FileChange change = stepChange.change();
            String before = original.get(change.filePath());
            text.append('\n');
            if (change.action() == FileChange.Action.DELETE) {
                text.append("Deleted ").append(change.filePath()).append('\n');
                continue;
            }
            String diff = before == null || change.action() == FileChange.Action.CREATE
                    ? null : LineDiff.unified(before, change.content(), 3);
            if (diff == null) {
                text.append(change.action() == FileChange.Action.CREATE ? "New file " : "Changed file ")
                        .append(change.filePath()).append(" (full text):\n")
                        .append(FixPrompts.clip(change.content(), settings.maxPromptFileChars())).append('\n');
            } else {
                text.append("Changed file ").append(change.filePath()).append(" (diff):\n")
                        .append(FixPrompts.clip(diff, settings.maxPromptFileChars()));
            }
        }
        if (changes.isEmpty()) {
            text.append("(no file has been changed yet)\n");
        }
        if (!unchanged.isEmpty()) {
            text.append("\nPlanned files left unchanged:");
            unchanged.forEach((path, reason) -> text.append("\n- ").append(path).append(": ").append(reason));
            text.append('\n');
        }
        if (!failed.isEmpty()) {
            text.append("\nPlanned files that could not be changed (the generated edits were rejected):");
            failed.forEach((path, reason) -> text.append("\n- ").append(path).append(": ").append(reason));
            text.append('\n');
        }
        RunBudgetContext budget = currentBudget();
        if (budget == null) {
            return planner.review(projectId, ref, context, issueBrief, plan, text.toString(),
                    current);
        }
        int tokens = (int) Math.min(budget.remainingTokens(),
                Math.round(budget.maxTokensPerJob() * REVIEW_BUDGET_SHARE));
        double costEur = Math.min(budget.remainingCostEur(), budget.maxCostEurPerJob() * REVIEW_BUDGET_SHARE);
        try (RunBudgetContext.Slice _ = budget.openSlice("completeness check", tokens, costEur)) {
            return planner.review(projectId, ref, context, issueBrief, plan, text.toString(),
                    current);
        }
    }

    /** Missing items compared without case, spacing or punctuation differences, to notice a repeated answer. */
    private static Set<String> normalized(List<String> items) {
        Set<String> result = new HashSet<>();
        items.forEach(item -> result.add(item.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", " ").strip()));
        return result;
    }

    /** The current text of every file the fix knows: the original, with the changes so far applied. */
    private static Map<String, String> currentContents(Map<String, String> original,
                                                       Map<String, StepChange> changes) {
        Map<String, String> current = new HashMap<>(original);
        for (StepChange stepChange : changes.values()) {
            FileChange change = stepChange.change();
            if (change.action() == FileChange.Action.DELETE) {
                current.remove(change.filePath());
            } else {
                current.put(change.filePath(), change.content());
            }
        }
        return current;
    }

    /** Adds generated changes; a later change to a file replaces the earlier one, and a new file stays CREATE. */
    private static void merge(Generated generated,
                              Map<String, StepChange> changes,
                              Map<String, String> unchanged,
                              Map<String, String> failed) {
        for (StepChange stepChange : generated.changes()) {
            String path = stepChange.change().filePath();
            StepChange prior = changes.get(path);
            FileChange change = stepChange.change();
            if (prior != null && prior.change().action() == FileChange.Action.CREATE) {
                if (change.action() == FileChange.Action.DELETE) {
                    changes.remove(path);
                    continue;
                }
                change = new FileChange(path, FileChange.Action.CREATE, change.content());
            }
            changes.put(path, new StepChange(change, stepChange.digest()));
            unchanged.remove(path);
            failed.remove(path);
        }
        generated.unchanged().forEach((path, reason) -> {
            if (!changes.containsKey(path)) {
                unchanged.putIfAbsent(path, reason);
                failed.remove(path);
            }
        });
        generated.failed().forEach((path, reason) -> {
            if (!changes.containsKey(path) && !unchanged.containsKey(path)) {
                failed.put(path, reason);
            }
        });
    }

    private static void addInstruction(Map<String, Set<String>> instructions, FixPlan.PlannedFile file) {
        if (file.instructions() != null && !file.instructions().isBlank()) {
            instructions.computeIfAbsent(file.path(), path -> new LinkedHashSet<>())
                    .add(file.instructions().strip());
        }
    }

    /** A list item must stay on one line, or the "Not complete yet" section can no longer be found and replaced. */
    private static String oneLine(String text) {
        String single = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return single.length() > 400 ? single.substring(0, 400) + "..." : single;
    }

    private static boolean enoughBudgetForCompletion() {
        RunBudgetContext budget = currentBudget();
        return budget == null
                || (budget.remainingTokens() >= budget.maxTokensPerJob() * MIN_COMPLETION_BUDGET_SHARE
                && budget.remainingCostEur() >= budget.maxCostEurPerJob() * MIN_COMPLETION_BUDGET_SHARE
                && budget.remainingNanos() > 0);
    }

    /** A slice limit or an unusable answer only ends the completion work; a run over its own budget still stops. */
    private static void rethrowIfRunIsOverBudget(RuntimeException exception) {
        RunBudgetContext budget = currentBudget();
        if (exception instanceof BudgetExceededException && budget != null
                && (budget.runRemainingTokens() == 0 || budget.runRemainingCostEur() <= 0
                || budget.remainingNanos() == 0)) {
            throw exception;
        }
    }

    /**
     * What generation steps produced: changed files, assigned files reported as needing no change, and the files of
     * steps whose output was still rejected after every attempt (with the reason).
     */
    private record Generated(List<StepChange> changes, Map<String, String> unchanged, Map<String, String> failed) {}

    /**
     * Generates a plan one step (a file, or the files of one module) at a time, each under its own budget slice.
     *
     * @param earlierChanges changes from before this plan, shown to the model for consistency
     * @param reserveShare   share of the remaining budget that the steps leave for later work
     */
    private Generated generateSteps(String projectId,
                                    RepositoryContext context,
                                    String issueBrief,
                                    FixPlan plan,
                                    Map<String, String> baseContents,
                                    List<StepChange> earlierChanges,
                                    double reserveShare) {
        List<List<FixPlan.PlannedFile>> steps = plan.steps();
        RunBudgetContext budget = currentBudget();
        long reserveTokens = budget == null ? 0 : Math.round(budget.remainingTokens() * reserveShare);
        double reserveCostEur = budget == null ? 0 : budget.remainingCostEur() * reserveShare;
        List<StepChange> generated = new ArrayList<>();
        Map<String, String> unchanged = new LinkedHashMap<>();
        Map<String, String> failed = new LinkedHashMap<>();
        for (int index = 0; index < steps.size(); index++) {
            List<FixPlan.PlannedFile> step = steps.get(index);
            List<StepChange> earlier = new ArrayList<>(earlierChanges);
            earlier.addAll(generated);
            String label = "fix step " + (index + 1) + " of " + steps.size();
            StepResult result;
            try {
                if (budget == null) {
                    result = generateStep(projectId, context, issueBrief, plan, step, baseContents, earlier);
                } else {
                    int stepsLeft = steps.size() - index;
                    int tokens = (int) Math.min(Integer.MAX_VALUE,
                            Math.max(0, budget.remainingTokens() - reserveTokens) / stepsLeft);
                    double costEur = Math.max(0, budget.remainingCostEur() - reserveCostEur) / stepsLeft;
                    try (RunBudgetContext.Slice _ = budget.openSlice(label, tokens, costEur)) {
                        result = generateStep(projectId, context, issueBrief, plan, step, baseContents, earlier);
                    }
                }
            } catch (ModelOutputRejectedException | BudgetExceededException exception) {
                // One step that cannot be generated does not cost the others; its files are reported as a gap.
                rethrowIfRunIsOverBudget(exception);
                LOGGER.warn("Fix step failed, continuing with the other steps: projectId={}, step={}, files={}, "
                        + "reason={}", projectId, label, step.stream().map(file -> file.path()).toList(),
                        exception.getMessage());
                step.forEach(file -> failed.put(file.path(), exception.getMessage()));
                continue;
            }
            generated.addAll(result.changes());
            unchanged.putAll(result.unchanged());
            if (!result.failed().isEmpty()) {
                LOGGER.warn("Fix step left files without a valid change, continuing with the other steps: "
                        + "projectId={}, step={}, files={}, reason={}", projectId, label,
                        result.failed().keySet(), String.join(" | ", result.failed().values()));
                failed.putAll(result.failed());
            }
        }
        return new Generated(generated, unchanged, failed);
    }

    /**
     * What one generation step returned: the files it changed, the assigned files it says need no change, and the
     * assigned files for which no valid change came back after every attempt (with the reason).
     */
    private record StepResult(List<StepChange> changes, Map<String, String> unchanged, Map<String, String> failed) {}

    /**
     * Generates one step. Every file of the step is judged on its own: a file whose change applies is kept, and a
     * retry asks only for the files that are still open (with what was wrong with each), so one bad edit does not
     * throw away the good ones. A change the model gives for a file the plan assigns to another step is dropped
     * before its edits are applied; that step generates it.
     */
    private StepResult generateStep(String projectId,
                                    RepositoryContext context,
                                    String issueBrief,
                                    FixPlan plan,
                                    List<FixPlan.PlannedFile> step,
                                    Map<String, String> baseContents,
                                    List<StepChange> earlier) {
        Map<String, FixPlan.PlannedFile> open = new LinkedHashMap<>();
        step.forEach(file -> open.put(file.path(), file));
        Set<String> otherSteps = new HashSet<>();
        plan.files().forEach(file -> {
            if (!open.containsKey(file.path())) {
                otherSteps.add(file.path());
            }
        });
        List<StepChange> accepted = new ArrayList<>();
        Map<String, String> unchanged = new LinkedHashMap<>();
        String feedback = null;
        for (int attempt = 1; ; attempt++) {
            boolean lastAttempt = attempt >= settings.stepAttempts();
            List<StepChange> shown = new ArrayList<>(earlier);
            shown.addAll(accepted);
            ModelResponse response;
            try {
                response = promptPipeline.complete(new PromptInput(
                        UseCaseType.ISSUE_FIX,
                        "Implement only the assigned part of an approved fix plan for the issue. "
                                + "Make the smallest complete change; do not claim tests were run.\n\n"
                                + STEP_RESPONSE_CONTRACT,
                        "gitlab_issue_fix_step",
                        stepContent(issueBrief, plan, List.copyOf(open.values()), baseContents, shown, feedback),
                        projectId, context.agentsMd(), true, settings.stepMaxOutputTokens(), 0.1, "fixing"));
            } catch (BudgetExceededException exception) {
                // A retry that no longer fits the step's slice keeps what the earlier attempt produced.
                rethrowIfRunIsOverBudget(exception);
                if (accepted.isEmpty() && unchanged.isEmpty()) {
                    throw exception;
                }
                Map<String, String> failed = new LinkedHashMap<>();
                open.keySet().forEach(path -> failed.put(path, exception.getMessage()));
                return new StepResult(accepted, unchanged, failed);
            }
            Map<String, String> problems = new LinkedHashMap<>();
            List<String> notes = new ArrayList<>();
            String answerProblem = null;
            try {
                readStepAnswer(parseJson(response.content()), open, otherSteps, baseContents, lastAttempt,
                        accepted, unchanged, problems, notes, projectId);
            } catch (ModelOutputRejectedException exception) {
                answerProblem = exception.getMessage();
            }
            if (open.isEmpty()) {
                return new StepResult(accepted, unchanged, Map.of());
            }
            String reason = answerProblem != null ? answerProblem : stepProblems(open.keySet(), problems, notes);
            if (lastAttempt) {
                Map<String, String> failed = new LinkedHashMap<>();
                for (String path : open.keySet()) {
                    failed.put(path, answerProblem != null ? answerProblem
                            : problems.getOrDefault(path, stepProblems(Set.of(path), Map.of(), notes)));
                }
                return new StepResult(accepted, unchanged, failed);
            }
            LOGGER.warn("Fix step output rejected, retrying: projectId={}, attempt={}, outputChars={}, kept={}, "
                            + "open={}, reason={}", projectId, attempt,
                    response.content() == null ? 0 : response.content().length(),
                    accepted.size() + unchanged.size(), open.keySet(), reason);
            LOGGER.debug("Rejected fix step output: {}", FixPrompts.clip(
                    response.content() == null ? "" : response.content(), 4_000));
            feedback = reason;
            if (!accepted.isEmpty() || !unchanged.isEmpty()) {
                feedback += "\nThe other files of this step were accepted; answer only for the files listed under "
                        + "\"Assigned to this step\".";
            }
            if (feedback.contains("returned invalid JSON")) {
                feedback += "\nEscape every double quote inside a string as \\\" and every line break as \\n, "
                        + "and answer with the JSON object only.";
            }
            if (feedback.contains(EditBlockApplier.NO_CHANGE_MESSAGE)) {
                feedback += "\nIf a file already needs no change, list it under \"unchanged\" with a reason "
                        + "instead of sending an edit.";
            }
        }
    }

    /**
     * Reads one step answer file by file. Accepted changes and unchanged entries are added to {@code accepted} and
     * {@code unchanged} and their files removed from {@code open}; what was wrong with an open file goes to
     * {@code problems}, and remarks about files outside the step to {@code notes}.
     */
    private void readStepAnswer(JsonNode root,
                                Map<String, FixPlan.PlannedFile> open,
                                Set<String> otherSteps,
                                Map<String, String> baseContents,
                                boolean lastAttempt,
                                List<StepChange> accepted,
                                Map<String, String> unchanged,
                                Map<String, String> problems,
                                List<String> notes,
                                String projectId) {
        if (!root.isObject()) {
            throw new ModelOutputRejectedException("Fixing model response must be a JSON object");
        }
        Set<String> seen = new HashSet<>();
        List<String> dropped = new ArrayList<>();
        Map<String, StepChange> changed = new LinkedHashMap<>();
        for (JsonNode node : root.path("changes")) {
            String rawPath = textValue(node, "filePath");
            String action = textValue(node, "action");
            if (rawPath == null || rawPath.isBlank() || action == null) {
                notes.add("A change without \"filePath\" or \"action\" was ignored.");
                continue;
            }
            String path = rawPath.strip().replace('\\', '/');
            if (otherSteps.contains(path)) {
                dropped.add(path);
                continue;
            }
            FixPlan.PlannedFile planned = open.get(path);
            if (planned == null) {
                if (!changed.containsKey(path) && accepted.stream().noneMatch(c -> c.change().filePath().equals(path))
                        && !unchanged.containsKey(path)) {
                    notes.add("Change to " + path + " is not part of this step; change only: "
                            + String.join(", ", open.keySet()));
                }
                continue;
            }
            if (!seen.add(path)) {
                problems.put(path, path + " is listed more than once; give one change with all its edits.");
                changed.remove(path);
                continue;
            }
            if (FileActions.meansUnchanged(action)) {
                String reason = textValue(node, "reason");
                unchanged.put(path, reason == null || reason.isBlank() ? "no change needed"
                        : FixPrompts.clip(reason.strip(), MAX_UNCHANGED_REASON_CHARS));
                continue;
            }
            try {
                StepChange change = parseChangeNode(node, path, action, baseContents);
                if (change.change().action() != planned.action()) {
                    throw new ModelOutputRejectedException("The plan says " + planned.action() + " for " + path
                            + " but the change uses " + change.change().action());
                }
                rejectBrokenJava(List.of(change), baseContents);
                changed.put(path, change);
            } catch (EditBlockApplier.NoChangeException exception) {
                if (lastAttempt) {
                    // One stuck file does not cost the whole fix; it is reported as unchanged.
                    unchanged.put(path, "the proposed edits did not change the file");
                } else {
                    problems.put(path, path + ": " + exception.getMessage());
                }
            } catch (ModelOutputRejectedException exception) {
                problems.put(path, exception.getMessage().startsWith(path) ? exception.getMessage()
                        : path + ": " + exception.getMessage());
            }
        }
        for (JsonNode node : root.path("unchanged")) {
            String rawPath = textValue(node, "filePath");
            if (rawPath == null || rawPath.isBlank()) {
                notes.add("Every \"unchanged\" entry needs a filePath.");
                continue;
            }
            String path = rawPath.strip().replace('\\', '/');
            if (!open.containsKey(path)) {
                if (!otherSteps.contains(path) && !unchanged.containsKey(path)) {
                    notes.add(path + " is not part of this step; list as unchanged only: "
                            + String.join(", ", open.keySet()));
                }
                continue;
            }
            if (changed.containsKey(path) || problems.containsKey(path)) {
                continue; // a change was given for it; that answer counts
            }
            String reason = textValue(node, "reason");
            reason = reason == null || reason.isBlank() ? "no reason given" : reason.strip();
            unchanged.put(path, FixPrompts.clip(reason, MAX_UNCHANGED_REASON_CHARS));
        }
        if (!dropped.isEmpty()) {
            LOGGER.info("Fix step also answered for files of other steps, ignored: projectId={}, files={}",
                    projectId, dropped);
        }
        changed.forEach((path, change) -> {
            accepted.add(change);
            unchanged.remove(path);
        });
        open.keySet().removeIf(path -> changed.containsKey(path) || unchanged.containsKey(path));
    }

    /** What the model must correct for the files that are still open. */
    private static String stepProblems(Set<String> openPaths, Map<String, String> problems, List<String> notes) {
        List<String> lines = new ArrayList<>();
        List<String> silent = new ArrayList<>();
        for (String path : openPaths) {
            if (problems.containsKey(path)) {
                lines.add(problems.get(path));
            } else {
                silent.add(path);
            }
        }
        if (!silent.isEmpty()) {
            lines.add("No change was given for " + String.join(", ", silent) + ". Every file assigned to this step "
                    + "needs a change, or an entry under \"unchanged\" with a reason.");
        }
        lines.addAll(notes);
        return String.join("\n", lines);
    }

        private String stepContent(String issueBrief,
                               FixPlan plan,
                               List<FixPlan.PlannedFile> step,
                               Map<String, String> baseContents,
                               List<StepChange> earlier,
                               String feedback) {
        StringBuilder content = new StringBuilder(FixPrompts.clip(issueBrief, MAX_BRIEF_CHARS))
                .append("\n\nApproved plan: ").append(plan.summary()).append("\nAll planned files:");
        for (FixPlan.PlannedFile file : plan.files()) {
            content.append("\n- ").append(file.action()).append(' ').append(file.path());
            if (file.instructions() != null && !file.instructions().isBlank()) {
                content.append(": ").append(file.instructions());
            }
        }
        content.append("\n\nAssigned to this step:");
        for (FixPlan.PlannedFile file : step) {
            content.append("\nFile ").append(file.path()).append(" (").append(file.action()).append("):\n");
            String current = baseContents.get(file.path());
            content.append(current == null ? "(new file; it does not exist yet)"
                    : FixPrompts.clip(current, settings.maxPromptFileChars())).append('\n');
        }
        appendRelatedFiles(content, plan, step, baseContents);
        if (!earlier.isEmpty()) {
            content.append("\nChanges already generated for other files of this fix (for consistency):");
            for (StepChange change : earlier) {
                content.append("\n- ").append(change.change().action()).append(' ')
                        .append(change.change().filePath()).append(":\n").append(change.digest());
            }
        }
        if (feedback != null) {
            content.append("\n\nYour previous answer was rejected: ").append(feedback)
                    .append("\nReturn the corrected JSON object.");
        }
        return content.toString();
    }

    /**
     * Shows the read-only files this step's code is likely to use: those whose type name appears in the step's
     * files or in the plan's instructions. A model that cannot see an enum or DTO invents its members.
     */
    private static void appendRelatedFiles(StringBuilder content,
                                           FixPlan plan,
                                           List<FixPlan.PlannedFile> step,
                                           Map<String, String> baseContents) {
        StringBuilder relevantText = new StringBuilder(plan.summary());
        plan.files().forEach(file -> relevantText.append('\n').append(file.instructions()));
        step.forEach(file -> relevantText.append('\n').append(baseContents.getOrDefault(file.path(), "")));
        Set<String> assigned = new HashSet<>();
        step.forEach(file -> assigned.add(file.path()));
        boolean heading = false;
        for (Map.Entry<String, String> related : plan.relatedContents().entrySet()) {
            String type = FixPrompts.typeName(related.getKey());
            if (assigned.contains(related.getKey()) || type == null
                    || !FixPrompts.mentions(relevantText.toString(), type)) {
                continue;
            }
            if (!heading) {
                content.append("\nRelated files (read only; use only names that exist here, do not change them):");
                heading = true;
            }
            content.append("\nFile ").append(related.getKey()).append(":\n")
                    .append(FixPrompts.clip(related.getValue(), FixPrompts.RELATED_FILE_CHARS)).append('\n');
        }
    }

    private static String mergeRequestTitle(FixPlan plan) {
        String title = plan.summary().lines().findFirst().orElse(plan.summary()).strip();
        return title.length() > MAX_TITLE_CHARS ? title.substring(0, MAX_TITLE_CHARS) : title;
    }

    private static RunBudgetContext currentBudget() {
        return RunBudgetContext.CURRENT.isBound() ? RunBudgetContext.CURRENT.get() : null;
    }

    public RunStatus fixReviewComment(WebhookTask task) {
        requireUseCase(task, UseCaseType.COMMENT_FIX);
        String discussionId = task.attributes().get("discussionId");
        try {
            return doFixReviewComment(task, discussionId);
        } catch (RuntimeException exception) {
            failureNotifier.notifyCommentFixFailure(
                    task.projectId(), task.targetIid(), discussionId, exception);
            throw exception;
        }
    }

    private RunStatus doFixReviewComment(WebhookTask task, String discussionId) {
        RepositoryContext context = rulesLoader.load(task.projectId());
        if (!context.rules().enabledUseCases().commentFix()) {
            LOGGER.info("Comment fix skipped (disabled in repository rules): projectId={}, mr=!{}",
                    task.projectId(), task.targetIid());
            return RunStatus.SKIPPED;
        }
        MergeRequestDetails mr = scmPort.getMergeRequest(task.projectId(), task.targetIid());
        String noteId = task.attributes().get("noteId");
        List<DiscussionThread> discussion = scmPort.getMergeRequestDiscussions(task.projectId(), task.targetIid())
                .stream()
                .filter(thread -> Objects.equals(thread.discussionId(), discussionId))
                .toList();
        DiscussionThread request = discussion.stream()
                .filter(thread -> noteId == null || noteId.isBlank()
                        || Objects.equals(thread.noteId(), noteId))
                .findFirst()
                .orElse(null);
        if (request != null && (request.filePath() == null || request.filePath().isBlank())
                && mr.sourceBranch() != null && !mr.sourceBranch().isBlank()) {
            // A general comment asks for work on the merge request as a whole, not on one file.
            return fixWholeMergeRequest(task, context, mr, discussionId, discussion);
        }
        if (request == null || request.filePath() == null || request.filePath().isBlank()
                || mr.sourceBranch() == null || mr.sourceBranch().isBlank()) {
            LOGGER.info("Comment fix skipped (missing discussion context or file path): projectId={}, mr=!{}, discussionId={}",
                    task.projectId(), task.targetIid(), discussionId);
            String skipReason = (mr.sourceBranch() == null || mr.sourceBranch().isBlank())
                    ? "the merge request has no source branch"
                    : (request == null
                            ? "the review discussion context could not be found"
                            : "no file path was found on this comment");
            failureNotifier.notifyCommentFixFailure(task.projectId(), task.targetIid(), discussionId, skipReason);
            return RunStatus.SKIPPED;
        }
        // The bot's own MR is already a proposal: fix it in place. Anyone else's branch is never pushed to.
        boolean ownBranch = mr.sourceBranch().startsWith(botIdentity.slug() + "/");
        String branchName = ownBranch ? "" : commentFixBranchName(mr.iid(), discussionId);
        MergeRequestDetails existingProposal = ownBranch ? null : scmPort
                .findOpenMergeRequestIidBySourceBranch(task.projectId(), branchName)
                .map(proposalIid -> scmPort.getMergeRequest(task.projectId(), proposalIid))
                .orElse(null);
        if (existingProposal != null
                && (!"opened".equalsIgnoreCase(valueOrEmpty(existingProposal.state()))
                || !branchName.equals(existingProposal.sourceBranch())
                || !mr.sourceBranch().equals(existingProposal.targetBranch()))) {
            throw new IllegalStateException("Existing comment-fix proposal does not match its discussion branch");
        }
        String fixBranch = ownBranch ? mr.sourceBranch()
                : existingProposal == null ? branchName : existingProposal.sourceBranch();
        String fileBranch = ownBranch ? mr.sourceBranch()
                : existingProposal == null ? mr.sourceBranch() : existingProposal.sourceBranch();
        Optional<String> currentFile = scmPort.getFileContent(
                task.projectId(), request.filePath(), fileBranch);
        if (currentFile.isEmpty()) {
            LOGGER.info("Comment fix skipped (file not found on context branch): projectId={}, mr=!{}, branch={}, file={}",
                    task.projectId(), task.targetIid(), fileBranch, request.filePath());
            failureNotifier.notifyCommentFixFailure(task.projectId(), task.targetIid(), discussionId,
                    "file `" + request.filePath() + "` was not found on branch `" + fileBranch + "`");
            return RunStatus.SKIPPED;
        }

        StringBuilder history = new StringBuilder("Merge request: ")
                .append(injectionGuard.neutralize(mr.title(), task.projectId())).append('\n');
        for (DiscussionThread entry : discussion) {
            history.append(entry.authorUsername() == null ? "unknown" : entry.authorUsername())
                    .append(": ").append(injectionGuard.neutralize(entry.body(), task.projectId()))
                    .append('\n');
        }
        history.append("\nCurrent file: ").append(request.filePath()).append('\n')
                .append(currentFile.orElseThrow());
        FixPatch patch = generatePatch(task.projectId(), context, UseCaseType.COMMENT_FIX,
                "gitlab_review_discussion",
                "Address the review discussion using the current file. Only change the "
                        + "file under review; do not claim tests were run. Include a commitMessage and an "
                        + "explanation.",
                history.toString(), Map.of(request.filePath(), currentFile.orElseThrow()));
        validatePatch(patch, context.rules(), context.rules().review().excludedPaths(), task.projectId());
        if (patch.changes().stream().anyMatch(change -> !request.filePath().equals(change.filePath()))) {
            throw new ModelOutputRejectedException("Review-comment fixes may only change the reviewed file");
        }
        if (!ownBranch && existingProposal == null) {
            branchName = createFreshBranch(task.projectId(), branchName, mr.sourceBranch());
            fixBranch = branchName;
        }
        scmPort.commitChanges(task.projectId(), fixBranch, patch.commitMessage(), patch.changes());
        String explanation = patch.explanation().isBlank()
                ? "The requested change was committed to the proposal branch."
                : patch.explanation();
        if (ownBranch) {
            recordProposal(mr.iid());
            refreshRunEvidence(task.projectId(), mr);
            scmPort.replyToDiscussion(task.projectId(), task.targetIid(), discussionId,
                    "Committed the requested change to this merge request: " + explanation);
            LOGGER.info("Comment fix committed to the bot's own MR: projectId={}, mr=!{}, file={}, branch={}",
                    task.projectId(), mr.iid(), request.filePath(), fixBranch);
            return RunStatus.COMPLETED;
        }
        MergeRequestDetails proposal = existingProposal == null
                ? scmPort.createMergeRequest(
                        task.projectId(),
                        branchName,
                        mr.sourceBranch(),
                        "Review fix for !" + mr.iid(),
                        evidence.withRunEvidence(
                                "Proposed fix for a review discussion on !" + mr.iid() + ".\n\n" + explanation),
                        List.of(botIdentity.label("automated")))
                : existingProposal;
        recordProposal(proposal.iid());
        String proposalReference = "!" + proposal.iid();
        if (proposal.webUrl() != null && !proposal.webUrl().isBlank()) {
            proposalReference += " (" + proposal.webUrl() + ")";
        }
        scmPort.replyToDiscussion(task.projectId(), task.targetIid(), discussionId,
                (existingProposal == null ? "Opened" : "Updated")
                        + " proposal MR " + proposalReference + ": " + explanation);
        LOGGER.info("Comment fix completed: projectId={}, mr=!{}, file={}, branch={}, proposalMr=!{}, reusedProposal={}",
                task.projectId(), mr.iid(), request.filePath(), fixBranch,
                proposal == null ? "?" : proposal.iid(), existingProposal != null);
        return RunStatus.COMPLETED;
    }

    /**
     * Handles a bot mention in a general merge request comment ("implement the missing changes"): plans and
     * generates the change across files like an issue fix, starting from the MR branch as it is now.
     * <p>
     * On the bot's own MR (its source branch carries the bot prefix) the fix is committed to that branch and the
     * "Not complete yet" list in the description is updated: the MR is already a proposal, and a proposal on top
     * of it would only split the review. On anyone else's MR the bot never pushes to their branch; it opens (or
     * updates) a proposal MR targeting it, as for inline comments.
     */
    private RunStatus fixWholeMergeRequest(WebhookTask task,
                                           RepositoryContext context,
                                           MergeRequestDetails mr,
                                           String discussionId,
                                           List<DiscussionThread> discussion) {
        String projectId = task.projectId();
        boolean ownBranch = mr.sourceBranch().startsWith(botIdentity.slug() + "/");
        // Only a proposal MR on someone else's branch uses it; empty on the bot's own branch.
        String proposalBranch = ownBranch ? "" : botIdentity.branch("mr-fix-" + mr.iid() + "-"
                + discussionToken(discussionId));
        MergeRequestDetails existingProposal = ownBranch ? null : scmPort
                .findOpenMergeRequestIidBySourceBranch(projectId, proposalBranch)
                .map(proposalIid -> scmPort.getMergeRequest(projectId, proposalIid))
                .filter(found -> "opened".equalsIgnoreCase(valueOrEmpty(found.state()))
                        && proposalBranch.equals(found.sourceBranch())
                        && mr.sourceBranch().equals(found.targetBranch()))
                .orElse(null);
        String commitBranch = ownBranch ? mr.sourceBranch() : proposalBranch;
        String workRef = ownBranch || existingProposal != null ? commitBranch : mr.sourceBranch();

        String title = injectionGuard.neutralize(mr.title(), projectId);
        String checkBrief = mergeRequestBrief(projectId, context, mr, title, discussion);
        String brief = checkBrief + earlierCheckNote(projectId, mr);
        Map<String, String> seedFiles = loadRelevantFiles(projectId, workRef, brief);
        FixPlan plan = planFix(projectId, workRef, context, brief, title, seedFiles);
        if (plan.files().size() > settings.maxFilesPerFix()) {
            replyOnMergeRequest(projectId, mr.iid(), discussionId, botIdentity.name()
                    + " planned this request and it would change " + plan.files().size()
                    + " files, more than the limit of " + settings.maxFilesPerFix()
                    + " for one automated change, so nothing was committed. Please ask for a smaller part at a time.");
            LOGGER.info("MR comment fix skipped (plan too large): projectId={}, mr=!{}, plannedFiles={}",
                    projectId, mr.iid(), plan.files().size());
            return RunStatus.SKIPPED;
        }
        Implemented implemented = implementPlan(projectId, workRef, context, brief, checkBrief, plan,
                mergeRequestChanges(projectId, mr.iid()));
        FixPatch patch = implemented.patch();
        validatePatch(patch, context.rules(), context.rules().review().excludedPaths(), projectId);

        if (!ownBranch && existingProposal == null) {
            commitBranch = createFreshBranch(projectId, proposalBranch, mr.sourceBranch());
        }
        scmPort.commitChanges(projectId, commitBranch, patch.commitMessage(), patch.changes());
        String reply;
        if (ownBranch) {
            scmPort.updateMergeRequest(projectId, mr.iid(),
                    evidence.withRunEvidence(
                            updatedIncompleteSection(valueOrEmpty(mr.description()), implemented.missing())),
                    List.of(), List.of());
            recordProposal(mr.iid());
            reply = "Committed the requested changes to this merge request.";
        } else {
            MergeRequestDetails proposal = existingProposal != null ? existingProposal
                    : scmPort.createMergeRequest(projectId, commitBranch, mr.sourceBranch(),
                            "Follow-up for !" + mr.iid() + ": " + mergeRequestTitle(plan),
                            evidence.withRunEvidence("Proposed changes requested in a comment on !" + mr.iid()
                                    + ".\n\n" + patch.mrSummary()),
                            List.of(botIdentity.label("automated")));
            recordProposal(proposal.iid());
            String reference = "!" + proposal.iid()
                    + (proposal.webUrl() == null || proposal.webUrl().isBlank() ? "" : " (" + proposal.webUrl() + ")");
            reply = (existingProposal == null ? "Opened" : "Updated") + " proposal MR " + reference + ".";
        }
        StringBuilder message = new StringBuilder(reply).append("\n\nChanged files:");
        patch.changes().forEach(change -> message.append("\n- `").append(change.filePath()).append("` (")
                .append(change.action()).append(')'));
        if (!implemented.missing().isEmpty()) {
            message.append("\n\n").append(STILL_MISSING_HEADING);
            implemented.missing().forEach(item -> message.append("\n- ").append(oneLine(item)));
        }
        replyOnMergeRequest(projectId, mr.iid(), discussionId, guardrails.redact(message.toString(), projectId));
        LOGGER.info("MR comment fix completed: projectId={}, mr=!{}, branch={}, ownBranch={}, filesChanged={}, "
                        + "stillMissing={}", projectId, mr.iid(), commitBranch, ownBranch, patch.changes().size(),
                implemented.missing().size());
        return RunStatus.COMPLETED;
    }

    /** The merge request's own diff, so the completeness check sees what the branch already does. */
    private String mergeRequestChanges(String projectId, String mrIid) {
        List<DiffFile> diffs;
        try {
            diffs = scmPort.getMergeRequestDiffs(projectId, mrIid);
        } catch (RuntimeException exception) {
            LOGGER.warn("Merge request diff unavailable for the completeness check: projectId={}, mr=!{}, reason={}",
                    projectId, mrIid, exception.getMessage());
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (DiffFile diff : diffs == null ? List.<DiffFile>of() : diffs) {
            text.append('\n').append(diff.deletedFile() ? "Deleted " : diff.newFile() ? "New file " : "Changed file ")
                    .append(filePath(diff)).append(" (diff):\n")
                    .append(FixPrompts.clip(valueOrEmpty(diff.unifiedDiff()), MAX_PRIOR_DIFF_CHARS)).append('\n');
        }
        return FixPrompts.clip(text.toString(), settings.maxPromptFileChars());
    }

    /**
     * What a whole-MR request is about: the comment thread, the MR and the issue it closes. The bot's own lists of
     * missing items (in its replies and in the description) are left out of the thread and the description: they
     * are guesses of an earlier check, not requirements; see {@link #earlierCheckNote}.
     */
    private String mergeRequestBrief(String projectId,
                                     RepositoryContext context,
                                     MergeRequestDetails mr,
                                     String title,
                                     List<DiscussionThread> discussion) {
        StringBuilder brief = new StringBuilder("Request from a comment on merge request !").append(mr.iid())
                .append(". Work on top of the merge request branch as it is now; what it already contains ")
                .append("does not need to be redone.\n\nComment thread:\n");
        for (DiscussionThread entry : discussion) {
            String body = valueOrEmpty(entry.body());
            int report = body.indexOf(STILL_MISSING_HEADING);
            if (report >= 0) {
                body = body.substring(0, report).stripTrailing();
            }
            brief.append(entry.authorUsername() == null ? "unknown" : entry.authorUsername()).append(": ")
                    .append(injectionGuard.neutralize(body, projectId)).append('\n');
        }
        String description = INCOMPLETE_SECTION.matcher(
                injectionGuard.neutralize(valueOrEmpty(mr.description()), projectId)).replaceFirst("").strip();
        brief.append("\nMerge request: ").append(title).append("\nDescription:\n").append(description).append('\n');
        Matcher closes = CLOSES_ISSUE.matcher(valueOrEmpty(mr.description()));
        if (closes.find()) {
            try {
                IssueDetails issue = scmPort.getIssue(projectId, closes.group(1));
                String issueDescription = injectionGuard.neutralize(issue.description(), projectId);
                brief.append("\nLinked issue #").append(issue.iid()).append(": ")
                        .append(injectionGuard.neutralize(issue.title(), projectId))
                        .append("\nDescription:\n").append(issueDescription)
                        .append("\nAcceptance criteria:\n")
                        .append(acceptanceCriteria(issueDescription, context.rules().triage().acceptanceCriteriaHeading()))
                        .append('\n');
            } catch (RuntimeException exception) {
                LOGGER.warn("Linked issue #{} unavailable for MR comment fix: projectId={}, mr=!{}",
                        closes.group(1), projectId, mr.iid());
            }
        }
        return brief.toString();
    }

    private static final Pattern CLOSES_ISSUE = Pattern.compile(
            "(?i)\\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)\\s+#(\\d+)");
    /**
     * The "Not complete yet" list of the MR description, marked as the guess of an earlier check, for the planner
     * and the generation steps only. The completeness check judges against the issue and the request instead, so
     * an item an earlier check made up does not keep coming back as a requirement. Empty when there is no list.
     */
    private String earlierCheckNote(String projectId, MergeRequestDetails mr) {
        Matcher incomplete = INCOMPLETE_SECTION.matcher(
                injectionGuard.neutralize(valueOrEmpty(mr.description()), projectId));
        if (!incomplete.find()) {
            return "";
        }
        String items = incomplete.group().lines().skip(1).collect(java.util.stream.Collectors.joining("\n"));
        return items.isBlank() ? "" : "\nAn earlier automatic check listed these items as missing. It may be wrong: "
                + "check each item against the code and the issue, skip what the code already does or the issue "
                + "does not ask for, and implement the rest:\n" + items + '\n';
    }

    /** Heading of the list of missing items in the bot's reply to a comment fix. */
    private static final String STILL_MISSING_HEADING = "Still missing after this change:";
    private static final Pattern INCOMPLETE_SECTION = Pattern.compile(
            "\\*\\*Not complete yet\\.\\*\\*[^\\n]*(?:\\n- [^\\n]*)*");

    /** First line of the "Not complete yet" list; the hint tells a reviewer how to have the rest done. */
    private String incompleteIntro() {
        return "**Not complete yet.** " + botIdentity.name()
                + " checked these changes against the issue and found this still missing. Comment `@"
                + botIdentity.slug() + " implement missing changes` on this merge request to have "
                + botIdentity.name() + " add it, or finish it yourself before merging:";
    }

    /** Replaces the "Not complete yet" list of the bot's MR description with what is missing now. */
    private String updatedIncompleteSection(String description, List<String> missing) {
        StringBuilder section = new StringBuilder();
        if (missing.isEmpty()) {
            section.append("**Completed in a follow-up commit.** ").append(botIdentity.name())
                    .append(" added the changes that were listed as missing here.");
        } else {
            section.append(incompleteIntro());
            missing.forEach(item -> section.append("\n- ").append(oneLine(item)));
        }
        Matcher matcher = INCOMPLETE_SECTION.matcher(description);
        if (matcher.find()) {
            return description.substring(0, matcher.start()) + section + description.substring(matcher.end());
        }
        return missing.isEmpty() ? description : description + "\n\n" + section;
    }

    private void replyOnMergeRequest(String projectId, String mrIid, String discussionId, String body) {
        if (discussionId != null && !discussionId.isBlank()) {
            scmPort.replyToDiscussion(projectId, mrIid, discussionId, body);
        } else {
            scmPort.postMergeRequestComment(projectId, mrIid, body);
        }
    }

    private static String discussionToken(String discussionId) {
        if (discussionId == null || discussionId.isBlank()) {
            throw new IllegalArgumentException("Review-comment discussion ID must not be blank");
        }
        return UUID.nameUUIDFromBytes(discussionId.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Creates the branch, or a timestamped variant when the preferred name is taken: the branch of an earlier
     * proposal that was merged or closed still exists, and the stable name must not make a new request fail.
     */
    private String createFreshBranch(String projectId, String preferred, String sourceRef) {
        try {
            scmPort.createBranch(projectId, preferred, sourceRef);
            return preferred;
        } catch (RuntimeException exception) {
            String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(Locale.ROOT);
            if (!message.contains("already exists")) {
                throw exception;
            }
            String alternative = preferred + "-" + BRANCH_TIMESTAMP.format(clock.instant());
            scmPort.createBranch(projectId, alternative, sourceRef);
            return alternative;
        }
    }

    private static void recordProposal(String mergeRequestIid) {
        if (RunBudgetContext.CURRENT.isBound()) {
            RunBudgetContext.CURRENT.get().proposeMergeRequest(mergeRequestIid);
        }
    }

    private String commentFixBranchName(String mrIid, String discussionId) {
        if (discussionId == null || discussionId.isBlank()) {
            throw new IllegalArgumentException("Review-comment discussion ID must not be blank");
        }
        String discussionToken = UUID.nameUUIDFromBytes(discussionId.getBytes(StandardCharsets.UTF_8)).toString();
        return botIdentity.branch("comment-fix-" + mrIid + "-" + discussionToken);
    }

    public RunStatus fixPipelineFailure(
            String projectId, String mergeRequestIid, String pipelineId, int attemptNumber, String failureTrace) {
        if (projectId == null || projectId.isBlank()
                || mergeRequestIid == null || mergeRequestIid.isBlank()
                || pipelineId == null || !pipelineId.matches("[0-9]+")
                || attemptNumber < 1) {
            throw new IllegalArgumentException("Project, merge request, pipeline, and attempt identifiers are invalid");
        }
        if (RunBudgetContext.CURRENT.isBound()) {
            RunBudgetContext.CURRENT.get().markFixAttempt();
        }
        try {
            return doFixPipelineFailure(projectId, mergeRequestIid, pipelineId, attemptNumber, failureTrace);
        } catch (RuntimeException exception) {
            failureNotifier.notifyMergeRequestFailure(
                    projectId, mergeRequestIid, "fix pipeline #" + pipelineId + " failure", exception);
            throw exception;
        }
    }

    private RunStatus doFixPipelineFailure(
            String projectId, String mergeRequestIid, String pipelineId, int attemptNumber, String failureTrace) {
        RepositoryContext context = rulesLoader.load(projectId);
        MergeRequestDetails mr = scmPort.getMergeRequest(projectId, mergeRequestIid);
        if (mr.sourceBranch() == null || mr.sourceBranch().isBlank()) {
            LOGGER.info("Pipeline auto-fix skipped (missing source branch): projectId={}, mr=!{}",
                    projectId, mergeRequestIid);
            failureNotifier.notifyMergeRequestFailure(
                    projectId, mergeRequestIid, "fix pipeline #" + pipelineId + " failure",
                    "the merge request has no source branch");
            return RunStatus.SKIPPED;
        }
        List<DiffFile> diffs = scmPort.getMergeRequestDiffs(projectId, mergeRequestIid);
        StringBuilder files = new StringBuilder();
        Map<String, String> fileContents = new LinkedHashMap<>();
        for (DiffFile diff : diffs) {
            String path = filePath(diff);
            if (path == null || path.isBlank() || diff.deletedFile()) {
                continue;
            }
            if (fileContents.size() >= settings.maxFilesPerFix()) {
                files.append("\n(more changed files omitted)\n");
                break;
            }
            scmPort.getFileContent(projectId, path, mr.sourceBranch()).ifPresent(content -> {
                fileContents.put(path.replace('\\', '/'), content);
                files.append("\nFile ").append(path).append(":\n")
                        .append(FixPrompts.clip(content, settings.maxPromptFileChars())).append('\n');
            });
        }
        String forgeContent = "Deterministically extracted pipeline failure:\n"
                + valueOrEmpty(failureTrace) + "\nRelevant merge request files:\n" + files;
        boolean existingPipelineFixBranch = mr.sourceBranch().startsWith(botIdentity.branch("pipeline-fix-"));
        String changesBranch = existingPipelineFixBranch
                ? mr.sourceBranch()
                : botIdentity.branch("pipeline-fix-" + mr.iid() + "-" + pipelineId);
        FixPatch patch = generatePatch(projectId, context, UseCaseType.ISSUE_FIX,
                "gitlab_pipeline_failure",
                "Fix the supplied compilation or test failure. "
                        + "Include a commitMessage and an explanation. Do not claim tests were run.",
                forgeContent, fileContents);
        validatePatch(patch, context.rules(), context.rules().review().excludedPaths(), projectId);
        if (!existingPipelineFixBranch) {
            scmPort.createBranch(projectId, changesBranch, mr.sourceBranch());
        }
        scmPort.commitChanges(projectId, changesBranch, patch.commitMessage(), patch.changes());
        if (!existingPipelineFixBranch) {
            MergeRequestDetails proposal = scmPort.createMergeRequest(
                    projectId,
                    changesBranch,
                    mr.sourceBranch(),
                    "Pipeline fix for !" + mr.iid(),
                    evidence.withRunEvidence("Proposed CI fix for merge request !" + mr.iid() + ".\n\n"
                            + patch.mrSummary()),
                    List.of(botIdentity.label("automated"), botIdentity.label("auto-fix-ci")));
            if (proposal.iid() == null || proposal.iid().isBlank()) {
                throw new IllegalStateException("GitLab returned a pipeline-fix MR without an IID");
            }
            recordProposal(proposal.iid());
            pipelineFixAttemptPort.initializeAttempts(projectId, proposal.iid(), attemptNumber);
            LOGGER.info("Pipeline auto-fix proposed: projectId={}, sourceMr=!{}, proposalMr=!{}, "
                            + "branch={}, attempt={}",
                    projectId, mergeRequestIid, proposal.iid(), changesBranch, attemptNumber);
        } else {
            recordProposal(mr.iid());
            refreshRunEvidence(projectId, mr);
            LOGGER.info("Pipeline auto-fix committed to proposal branch: projectId={}, mr=!{}, "
                            + "branch={}, attempt={}, filesChanged={}",
                    projectId, mergeRequestIid, changesBranch, attemptNumber, patch.changes().size());
        }
        return RunStatus.COMPLETED;
    }

    private FixPatch generatePatch(String projectId,
                                   RepositoryContext context,
                                   UseCaseType useCase,
                                   String source,
                                   String instructions,
                                   String forgeContent,
                                   Map<String, String> baseContents) {
        ModelResponse response = promptPipeline.complete(new PromptInput(
                useCase, instructions + "\n\n" + PATCH_RESPONSE_CONTRACT,
                source, forgeContent, projectId,
                context.agentsMd(), true, settings.stepMaxOutputTokens(), 0.1, "fixing"));
        return parsePatch(response.content(), baseContents);
    }

    private JsonNode parseJson(String content) {
        if (content == null || content.isBlank()) {
            throw new ModelOutputRejectedException("Fixing model returned an empty patch");
        }
        try {
            return ModelJson.parse(objectMapper, content);
        } catch (JsonProcessingException exception) {
            throw new ModelOutputRejectedException("Fixing model returned invalid JSON ("
                    + ModelJson.describe(exception) + ")", exception);
        }
    }

    private FixPatch parsePatch(String content, Map<String, String> baseContents) {
        JsonNode root = parseJson(content);
        List<FileChange> changes = parseChanges(root, baseContents).stream().map(stepChange -> stepChange.change()).toList();
        String commitMessage = textValue(root, "commitMessage");
        String mrSummary = textValue(root, "mrSummary");
        String explanation = textValue(root, "explanation");
        if (commitMessage == null || commitMessage.isBlank()) {
            String fallbackSubject = firstNonBlank(explanation, mrSummary);
            if (fallbackSubject == null) {
                throw new ModelOutputRejectedException(
                        "Fixing model response must include a commitMessage or a non-empty explanation/mrSummary");
            }
            commitMessage = fallbackSubject.lines().findFirst().orElse("").trim();
            if (commitMessage.isBlank()) {
                throw new ModelOutputRejectedException(
                        "Fixing model response must include a non-empty commitMessage or explanation/mrSummary");
            }
            LOGGER.warn("Fixing model omitted commitMessage; deriving commit subject from its explanation/summary");
        }
        String description = mrSummary == null ? "" : mrSummary.trim();
        if (description.isBlank()) {
            description = explanation == null ? "" : explanation.trim();
        }
        if (description.isBlank()) {
            description = commitMessage.trim();
        }
        return new FixPatch(List.copyOf(changes), commitMessage.trim(), description,
                explanation == null ? "" : explanation.trim(), Map.copyOf(baseContents));
    }

    /**
     * Reads the {@code changes} array. UPDATE changes carry edit blocks that are applied to the file's
     * current text in {@code baseContents}; a full {@code content} is still accepted for UPDATE.
     */
    private List<StepChange> parseChanges(JsonNode root, Map<String, String> baseContents) {
        JsonNode changesNode = root.path("changes");
        if (!root.isObject() || !changesNode.isArray()) {
            throw new ModelOutputRejectedException("Fixing model response must include 'changes' as a JSON array");
        }
        if (changesNode.isEmpty()) {
            throw new ModelOutputRejectedException(
                    "Fixing model response returned an empty 'changes' array; at least one change is required");
        }
        return parseChangeNodes(changesNode, baseContents);
    }

private List<StepChange> parseChangeNodes(JsonNode changesNode, Map<String, String> baseContents) {
        List<StepChange> changes = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        for (JsonNode node : changesNode) {
            String rawPath = textValue(node, "filePath");
            String action = textValue(node, "action");
            if (rawPath == null || action == null || !paths.add(rawPath.replace('\\', '/'))) {
                throw new ModelOutputRejectedException("Fixing model returned an invalid or duplicate file change");
            }
            String path = rawPath.replace('\\', '/');
            try {
                changes.add(parseChangeNode(node, path, action, baseContents));
            } catch (EditBlockApplier.NoChangeException exception) {
                throw new ModelOutputRejectedException(path + ": " + exception.getMessage(), exception);
            }
        }
        rejectBrokenJava(changes, baseContents);
        return changes;
    }

    /**
     * Reads one entry of a {@code changes} array. UPDATE edit blocks are applied to the file's current text; an
     * {@link EditBlockApplier.NoChangeException} is passed on so the caller can decide what a no-op means.
     */
    private StepChange parseChangeNode(JsonNode node, String path, String action, Map<String, String> baseContents) {
        FileChange.Action parsedAction = FileActions.parse(action, "Fixing model");
        String fileContent = textValue(node, "content");
        JsonNode editsNode = node.path("edits");
        if (parsedAction == FileChange.Action.UPDATE && editsNode.isArray() && !editsNode.isEmpty()) {
            String current = baseContents.get(path);
            if (current == null) {
                throw new ModelOutputRejectedException("Edits cannot be applied to " + path
                        + " because its current content was not provided");
            }
            List<EditBlock> edits = new ArrayList<>();
            for (JsonNode edit : editsNode) {
                String inserted = textValue(edit, "insert") != null ? textValue(edit, "insert") : textValue(edit, "text");
                if (edit.path("insertAtEnd").asBoolean(false)) {
                    if (inserted == null || inserted.isBlank()) {
                        throw new ModelOutputRejectedException("Every \"insertAtEnd\" edit for " + path
                                + " needs the text to add in \"insert\"");
                    }
                    edits.add(EditBlock.insertAtEnd(inserted));
                    continue;
                }
                String after = textValue(edit, "insertAfter");
                String before = textValue(edit, "insertBefore");
                if (after != null || before != null) {
                    String anchor = after != null ? after : before;
                    if (anchor.isBlank() || inserted == null || inserted.isBlank()) {
                        throw new ModelOutputRejectedException("Every insert for " + path
                                + " needs an existing line in \"insertAfter\" or \"insertBefore\" and the "
                                + "text to add in \"insert\"");
                    }
                    edits.add(after != null ? EditBlock.insertAfter(anchor, inserted)
                            : EditBlock.insertBefore(anchor, inserted));
                    continue;
                }
                String search = textValue(edit, "search");
                if (search == null || search.isEmpty()) {
                    throw new ModelOutputRejectedException("Every edit for " + path
                            + " needs non-empty \"search\" text and a \"replace\" text, an "
                            + "\"insertAfter\" / \"insertBefore\" line with \"insert\" text, or "
                            + "\"insertAtEnd\": true with \"insert\" text");
                }
                String replace = textValue(edit, "replace");
                edits.add(new EditBlock(search, replace == null ? "" : replace));
            }
            for (EditBlock edit : edits) {
                if (edit.replace() != null && edit.replace().contains("[REDACTED_")
                        && !current.contains("[REDACTED_")) {
                    throw new ModelOutputRejectedException(path + ": an edit contains a \"[REDACTED_...]\" "
                            + "placeholder. Those only stand in for hidden values in what you were shown; never "
                            + "write them into the file, and leave lines that contain one untouched.");
                }
            }
            String updated;
            try {
                updated = EditBlockApplier.apply(current, edits);
            } catch (EditBlockApplier.NoChangeException exception) {
                throw exception;
            } catch (EditBlockApplier.EditApplyException exception) {
                throw new ModelOutputRejectedException(path + ": " + exception.getMessage(), exception);
            }
            return new StepChange(new FileChange(path, parsedAction, updated),
                    digest(edits.stream().map(editBlock -> editBlock.replace()).collect(
                            java.util.stream.Collectors.joining("\n...\n"))));
        }
        if (parsedAction != FileChange.Action.DELETE && fileContent == null) {
            throw new ModelOutputRejectedException("Create and update changes require file content"
                    + (parsedAction == FileChange.Action.UPDATE ? " or edits" : ""));
        }
        return new StepChange(new FileChange(path, parsedAction, fileContent),
                digest(fileContent == null ? "(deleted)" : fileContent));
    }

        /**
     * Refuses a generated or edited {@code .java} file that no longer parses, so a stray fragment is sent back
     * to the model instead of reaching the repository. A file that already failed to parse before the change
     * is left alone.
     */
    private static void rejectBrokenJava(List<StepChange> changes, Map<String, String> baseContents) {
        for (StepChange step : changes) {
            FileChange change = step.change();
            if (change.action() == FileChange.Action.DELETE || change.content() == null
                    || !change.filePath().endsWith(".java")) {
                continue;
            }
            List<String> problems = JavaSyntaxChecker.problems(change.content());
            if (problems.isEmpty()) {
                continue;
            }
            String base = baseContents.get(change.filePath());
            if (base != null && !JavaSyntaxChecker.problems(base).isEmpty()) {
                continue;
            }
            throw new ModelOutputRejectedException(change.filePath() + " is not valid Java after this change ("
                    + String.join("; ", problems) + "). Look for a missing method signature, an unclosed "
                    + "block or a leftover fragment, and keep every method and class complete.");
        }
    }

    private static String digest(String text) {
        return text.length() > MAX_DIGEST_CHARS ? text.substring(0, MAX_DIGEST_CHARS) + "\n[...]" : text;
    }

    private void validatePatch(FixPatch patch,
                               RepositoryRules rules,
                               List<String> excludedPaths,
                               String projectId) {
        Set<String> normalizedPaths = new LinkedHashSet<>();
        for (FileChange change : patch.changes()) {
            String normalized = change.filePath().replace('\\', '/');
            if (RepositoryPaths.isUnsafe(normalized)) {
                throw new ModelOutputRejectedException("Fixing model returned an unsafe repository path");
            }
            if (!normalizedPaths.add(normalized)) {
                throw new ModelOutputRejectedException("Fixing model returned duplicate repository paths");
            }
            if (!excludedPaths.isEmpty() && RiskScorer.matchesAny(excludedPaths, normalized)) {
                throw new ModelOutputRejectedException("Fixing model attempted to modify an excluded path: " + normalized);
            }
            if (change.content() == null) {
                continue;
            }
            // Only what the change adds is checked: text that was already in the file is not the model's doing.
            ensureNoSecrets(addedText(patch.originals().get(change.filePath()), change.content()), projectId);
        }
        List<ConventionChecker.ForbiddenImport> forbiddenImports = rules.conventions().forbiddenImports()
                .stream()
                .map(forbidden -> new ConventionChecker.ForbiddenImport(
                        forbidden.pattern(), forbidden.reason()))
                .toList();
        List<DiffFile> generatedFiles = patch.changes().stream()
                .filter(change -> change.action() != FileChange.Action.DELETE && change.content() != null)
                .map(change -> asAddedFile(change, patch.originals().get(change.filePath())))
                .toList();
        List<ConventionChecker.Violation> violations = conventionChecker.findViolations(
                generatedFiles, forbiddenImports);
        if (!violations.isEmpty()) {
            ConventionChecker.Violation violation = violations.getFirst();
            throw new ModelOutputRejectedException("Generated file violates forbidden import "
                    + violation.pattern() + ": " + violation.reason());
        }
        ensureNoSecrets(patch.commitMessage(), projectId);
        ensureNoSecrets(patch.mrSummary(), projectId);
        ensureNoSecrets(patch.explanation(), projectId);
    }

    private void ensureNoSecrets(String generatedText, String projectId) {
        if (guardrails.containsSensitiveContent(generatedText)) {
            throw new ModelOutputRejectedException("Fixing model generated content that contains a secret or PII");
        }
    }

    private Map<String, String> loadRelevantFiles(String projectId, String ref, String sourceText) {
        int limit = settings.maxContextFiles();
        Set<String> paths = new LinkedHashSet<>();
        Matcher fileMatcher = FILE_REFERENCE.matcher(sourceText);
        while (fileMatcher.find() && paths.size() < limit) {
            paths.add(fileMatcher.group());
        }
        // Type names are matched to a path in the repository listing; a guessed root-level path never exists.
        Set<String> typeNames = new LinkedHashSet<>();
        Matcher typeMatcher = DECLARED_TYPE.matcher(sourceText);
        while (typeMatcher.find()) {
            typeNames.add(typeMatcher.group(1));
        }
        Matcher referencedTypeMatcher = REFERENCED_TYPE.matcher(sourceText);
        while (referencedTypeMatcher.find()) {
            typeNames.add(referencedTypeMatcher.group(1) == null
                    ? referencedTypeMatcher.group(2) : referencedTypeMatcher.group(1));
        }
        if (!typeNames.isEmpty() && paths.size() < limit) {
            Map<String, List<String>> byFileName = new HashMap<>();
            try {
                for (String listed : scmPort.listRepositoryFiles(projectId, ref, REPOSITORY_LISTING_CAP)) {
                    byFileName.computeIfAbsent(listed.substring(listed.lastIndexOf('/') + 1),
                            ignored -> new ArrayList<>()).add(listed);
                }
            } catch (RuntimeException exception) {
                LOGGER.warn("Repository listing unavailable for locating types: projectId={}", projectId);
            }
            for (String typeName : typeNames) {
                List<String> matches = byFileName.get(typeName + ".java");
                if (matches != null && matches.size() == 1 && paths.size() < limit) {
                    paths.add(matches.getFirst());
                }
            }
        }
        Map<String, String> files = new LinkedHashMap<>();
        for (String path : paths) {
            scmPort.getFileContent(projectId, path, ref).ifPresent(file -> files.put(path, file));
        }
        return files;
    }

    /** The lines of {@code content} that are not in {@code original} (all of them for a new file). */
    private static List<String> addedLines(String original, String content) {
        List<String> lines = content.lines().toList();
        if (original == null) {
            return lines;
        }
        Map<String, Integer> available = new HashMap<>();
        original.lines().forEach(line -> available.put(line, available.getOrDefault(line, 0) + 1));
        List<String> added = new ArrayList<>();
        for (String line : lines) {
            Integer left = available.get(line);
            if (left != null && left > 0) {
                available.put(line, left - 1);
            } else {
                added.add(line);
            }
        }
        return added;
    }

    private static String addedText(String original, String content) {
        return String.join("\n", addedLines(original, content));
    }

    private static DiffFile asAddedFile(FileChange change, String original) {
        List<String> lines = addedLines(original, change.content());
        String unifiedDiff = "@@ -0,0 +1," + lines.size() + " @@\n"
                + lines.stream().map(line -> "+" + line).collect(java.util.stream.Collectors.joining("\n"));
        return new DiffFile(change.filePath(), change.filePath(), false, false, false,
                unifiedDiff, lines.size(), 0);
    }

    private static String acceptanceCriteria(String description, String heading) {
        if (description == null || heading == null || heading.isBlank()) {
            return "";
        }
        int start = description.toLowerCase(Locale.ROOT).indexOf(heading.toLowerCase(Locale.ROOT));
        if (start < 0) {
            return "";
        }
        int contentStart = start + heading.length();
        Matcher nextHeading = Pattern.compile("(?m)^#{1,6}\\s+").matcher(description);
        if (nextHeading.find(contentStart)) {
            return description.substring(contentStart, nextHeading.start()).trim();
        }
        return description.substring(contentStart).trim();
    }

    private static String filePath(DiffFile diff) {
        return diff.newPath() == null || diff.newPath().isBlank() ? diff.oldPath() : diff.newPath();
    }

    private static String textValue(JsonNode json, String field) {
        JsonNode value = json.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String firstNonBlank(String preferred, String alternate) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred.trim();
        }
        return alternate == null || alternate.isBlank() ? null : alternate.trim();
    }

    private static void requireUseCase(WebhookTask task, UseCaseType expected) {
        Objects.requireNonNull(task, "task must not be null");
        if (task.useCase() != expected) {
            throw new IllegalArgumentException("FixerService expected " + expected + " but received " + task.useCase());
        }
    }

    /** @param originals the text of the files before the change, by path; only what the change added is validated */
    private record FixPatch(List<FileChange> changes, String commitMessage, String mrSummary, String explanation,
                            Map<String, String> originals) {}

    /** A generated change plus a short excerpt of its new text, shown to later steps for consistency. */
    private record StepChange(FileChange change, String digest) {}
}
