package com.willow.application.usecase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.port.out.PipelineFixAttemptPort;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.GuardrailsService;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.PromptInjectionGuard;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.UseCaseFailureNotifier;
import com.willow.application.service.WebhookTask;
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

import java.io.IOException;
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
            from the current file that occurs there exactly once (include enough surrounding lines to be
            unique); it is replaced by "replace". Never resend a whole existing file. DELETE needs no content.
            Change only the files assigned to this step. If an assigned file already does what the plan needs,
            do not invent an edit: list it under "unchanged" as {"filePath": "...", "reason": "..."} instead.
            Every assigned file must appear either in "changes" or in "unchanged". Do not return markdown
            fences or prose outside the JSON object.
            """.strip();
    private static final int MAX_DIGEST_CHARS = 1_500;
    private static final int MAX_BRIEF_CHARS = 8_000;
    private static final int MAX_UNCHANGED_REASON_CHARS = 300;
    private static final int MAX_TITLE_CHARS = 200;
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

        FixPlan plan = planFix(task.projectId(), context, issueBrief, title, seedFiles);
        if (plan.files().size() > settings.maxFilesPerFix()) {
            return requestSplit(task, issue, plan, readyLabel);
        }
        Map<String, String> baseContents = plan.knownContents();
        FixPatch patch = generatePlannedPatch(task.projectId(), context, issueBrief, plan, baseContents);
        validatePatch(patch, rules, rules.review().excludedPaths(), task.projectId());

        String branchName = botIdentity.branch("issue-" + issue.iid() + "-"
                + BRANCH_TIMESTAMP.format(clock.instant()));
        scmPort.createBranch(task.projectId(), branchName, context.defaultBranch());
        scmPort.commitChanges(task.projectId(), branchName, patch.commitMessage(), patch.changes());
        String mrDescription = "Closes #" + issue.iid() + "\n\n" + patch.mrSummary();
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
                            RepositoryContext context,
                            String issueBrief,
                            String fallbackSummary,
                            Map<String, String> seedFiles) {
        RunBudgetContext budget = currentBudget();
        if (budget == null) {
            return planner.plan(projectId, context.defaultBranch(), context, issueBrief, fallbackSummary, seedFiles);
        }
        double share = settings.planningBudgetShare();
        int tokens = (int) Math.min(budget.remainingTokens(), Math.round(budget.maxTokensPerJob() * share));
        double costEur = Math.min(budget.remainingCostEur(), budget.maxCostEurPerJob() * share);
        try (RunBudgetContext.Slice _ = budget.openSlice("fix planning", tokens, costEur)) {
            return planner.plan(projectId, context.defaultBranch(), context, issueBrief, fallbackSummary, seedFiles);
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

    /** Generates the plan one step (a file, or the files of one module) at a time, each under its own budget slice. */
    private FixPatch generatePlannedPatch(String projectId,
                                          RepositoryContext context,
                                          String issueBrief,
                                          FixPlan plan,
                                          Map<String, String> baseContents) {
        List<List<FixPlan.PlannedFile>> steps = plan.steps();
        RunBudgetContext budget = currentBudget();
        List<StepChange> generated = new ArrayList<>();
        Map<String, String> unchanged = new LinkedHashMap<>();
        for (int index = 0; index < steps.size(); index++) {
            List<FixPlan.PlannedFile> step = steps.get(index);
            String label = "fix step " + (index + 1) + " of " + steps.size();
            StepResult result;
            if (budget == null) {
                result = generateStep(projectId, context, issueBrief, plan, step, baseContents, generated);
            } else {
                int stepsLeft = steps.size() - index;
                int tokens = (int) Math.min(Integer.MAX_VALUE, budget.remainingTokens() / stepsLeft);
                double costEur = budget.remainingCostEur() / stepsLeft;
                try (RunBudgetContext.Slice _ = budget.openSlice(label, tokens, costEur)) {
                    result = generateStep(projectId, context, issueBrief, plan, step, baseContents, generated);
                }
            }
            generated.addAll(result.changes());
            unchanged.putAll(result.unchanged());
        }
        if (generated.isEmpty()) {
            throw new ModelOutputRejectedException("The fix changes no file: every planned file was reported as "
                    + "needing no change (" + String.join("; ", unchanged.entrySet().stream()
                    .map(entry -> entry.getKey() + ": " + entry.getValue()).toList()) + ")");
        }
        List<FileChange> changes = generated.stream().map(stepChange -> stepChange.change()).toList();
        // The description lists what is committed, not what was planned, so it cannot claim a file that is not there.
        Map<String, String> instructions = new HashMap<>();
        plan.files().forEach(file -> instructions.put(file.path(), file.instructions()));
        StringBuilder summary = new StringBuilder(plan.summary()).append("\n\nChanges:");
        for (FileChange change : changes) {
            summary.append("\n- `").append(change.filePath()).append("` (").append(change.action()).append(')');
            String instruction = instructions.get(change.filePath());
            if (instruction != null && !instruction.isBlank()) {
                summary.append(": ").append(instruction);
            }
        }
        if (!unchanged.isEmpty()) {
            summary.append("\n\nLeft unchanged:");
            unchanged.forEach((path, reason) -> summary.append("\n- `").append(path).append("`: ").append(reason));
        }
        return new FixPatch(changes, plan.commitMessage(), summary.toString(), "");
    }

    /** What one generation step returned: the files it changed and the assigned files it says need no change. */
    private record StepResult(List<StepChange> changes, Map<String, String> unchanged) {}

    private StepResult generateStep(String projectId,
                                          RepositoryContext context,
                                          String issueBrief,
                                          FixPlan plan,
                                          List<FixPlan.PlannedFile> step,
                                          Map<String, String> baseContents,
                                          List<StepChange> earlier) {
        String feedback = null;
        for (int attempt = 1; ; attempt++) {
            ModelResponse response = promptPipeline.complete(new PromptInput(
                    UseCaseType.ISSUE_FIX,
                    "Implement only the assigned part of an approved fix plan for the issue. "
                            + "Make the smallest complete change; do not claim tests were run.\n\n"
                            + STEP_RESPONSE_CONTRACT,
                    "gitlab_issue_fix_step",
                    stepContent(issueBrief, plan, step, baseContents, earlier, feedback),
                    projectId, context.agentsMd(), true, settings.stepMaxOutputTokens(), 0.1, "fixing"));
            try {
                // On the last attempt a file whose edits still change nothing is recorded as unchanged, so one
                // stuck file does not cost the whole fix.
                StepResult result = parseStepResult(parseJson(response.content()), baseContents,
                        attempt >= settings.stepAttempts());
                verifyStepScope(result.changes(), step);
                verifyStepCoverage(result, step);
                return result;
            } catch (IllegalArgumentException exception) {
                if (attempt >= settings.stepAttempts()) {
                    throw exception;
                }
                LOGGER.warn("Fix step output rejected, retrying: projectId={}, attempt={}, outputChars={}, reason={}",
                        projectId, attempt, response.content() == null ? 0 : response.content().length(),
                        exception.getMessage());
                LOGGER.debug("Rejected fix step output: {}", FixPrompts.clip(
                        response.content() == null ? "" : response.content(), 4_000));
                feedback = exception.getMessage();
                if (feedback.contains(EditBlockApplier.NO_CHANGE_MESSAGE)) {
                    feedback += " If this file already needs no change, list it under \"unchanged\" with a reason "
                            + "instead of sending an edit.";
                }
            }
        }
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

    /**
     * A step must account for every file assigned to it, as a change or as explicitly unchanged; a silently
     * skipped file would be a lie in the MR. Files reported unchanged must be assigned ones.
     */
    private static void verifyStepCoverage(StepResult result, List<FixPlan.PlannedFile> step) {
        Set<String> assigned = new HashSet<>();
        step.forEach(file -> assigned.add(file.path()));
        Set<String> accounted = new HashSet<>(result.unchanged().keySet());
        for (String path : result.unchanged().keySet()) {
            if (!assigned.contains(path)) {
                throw new ModelOutputRejectedException(path + " is not part of this step; list as unchanged only: "
                        + String.join(", ", assigned));
            }
        }
        result.changes().forEach(change -> {
            if (!accounted.add(change.change().filePath())) {
                throw new ModelOutputRejectedException(change.change().filePath()
                        + " is listed both as changed and as unchanged");
            }
        });
        List<String> missing = step.stream().map(FixPlan.PlannedFile::path).filter(path -> !accounted.contains(path))
                .toList();
        if (!missing.isEmpty()) {
            throw new ModelOutputRejectedException("No change was given for " + String.join(", ", missing)
                    + ". Every file assigned to this step needs a change, or an entry under \"unchanged\" "
                    + "with a reason.");
        }
    }

    private static void verifyStepScope(List<StepChange> changes, List<FixPlan.PlannedFile> step) {
        Map<String, FileChange.Action> allowed = new LinkedHashMap<>();
        step.forEach(file -> allowed.put(file.path(), file.action()));
        for (StepChange change : changes) {
            FileChange.Action planned = allowed.get(change.change().filePath());
            if (planned == null) {
                throw new ModelOutputRejectedException("Change to " + change.change().filePath()
                        + " is not part of this step; change only: " + String.join(", ", allowed.keySet()));
            }
            if (planned != change.change().action()) {
                throw new ModelOutputRejectedException("The plan says " + planned + " for "
                        + change.change().filePath() + " but the change uses " + change.change().action());
            }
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
        if (request == null || request.filePath() == null || request.filePath().isBlank()
                || mr.sourceBranch() == null || mr.sourceBranch().isBlank()) {
            LOGGER.info("Comment fix skipped (missing discussion context or file path): projectId={}, mr=!{}, discussionId={}",
                    task.projectId(), task.targetIid(), discussionId);
            String skipReason = (mr.sourceBranch() == null || mr.sourceBranch().isBlank())
                    ? "the merge request has no source branch"
                    : (request == null
                            ? "the review discussion context could not be found"
                            : "no file path was found on this comment (comment-fix requires an inline diff comment on a file)");
            failureNotifier.notifyCommentFixFailure(task.projectId(), task.targetIid(), discussionId, skipReason);
            return RunStatus.SKIPPED;
        }
        String branchName = commentFixBranchName(mr.iid(), discussionId);
        MergeRequestDetails existingProposal = scmPort
                .findOpenMergeRequestIidBySourceBranch(task.projectId(), branchName)
                .map(proposalIid -> scmPort.getMergeRequest(task.projectId(), proposalIid))
                .orElse(null);
        if (existingProposal != null
                && (!"opened".equalsIgnoreCase(valueOrEmpty(existingProposal.state()))
                || !branchName.equals(existingProposal.sourceBranch())
                || !mr.sourceBranch().equals(existingProposal.targetBranch()))) {
            throw new IllegalStateException("Existing comment-fix proposal does not match its discussion branch");
        }
        String fixBranch = existingProposal == null ? branchName : existingProposal.sourceBranch();
        String fileBranch = existingProposal == null ? mr.sourceBranch() : existingProposal.sourceBranch();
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
                "Address the review discussion using the current file. Return JSON with changes "
                        + "(filePath, action, content), commitMessage, and explanation. Only change the "
                        + "file under review; do not claim tests were run.",
                history.toString(), Map.of(request.filePath(), currentFile.orElseThrow()));
        validatePatch(patch, context.rules(), List.of(), task.projectId());
        if (patch.changes().stream().anyMatch(change -> !request.filePath().equals(change.filePath()))) {
            throw new ModelOutputRejectedException("Review-comment fixes may only change the reviewed file");
        }
        if (existingProposal == null) {
            scmPort.createBranch(task.projectId(), branchName, mr.sourceBranch());
        }
        scmPort.commitChanges(task.projectId(), fixBranch, patch.commitMessage(), patch.changes());
        String explanation = patch.explanation().isBlank()
                ? "The requested change was committed to the proposal branch."
                : patch.explanation();
        MergeRequestDetails proposal = existingProposal == null
                ? scmPort.createMergeRequest(
                        task.projectId(),
                        branchName,
                        mr.sourceBranch(),
                        "Review fix for !" + mr.iid(),
                        "Proposed fix for a review discussion on !" + mr.iid() + ".\n\n" + explanation,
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
            if (path == null || path.isBlank()) {
                continue;
            }
            scmPort.getFileContent(projectId, path, mr.sourceBranch()).ifPresent(content -> {
                fileContents.put(path.replace('\\', '/'), content);
                files.append("\nFile ").append(path).append(":\n").append(content).append('\n');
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
                        + "Return JSON with changes (filePath, action, content), commitMessage, and explanation. "
                        + "Do not claim tests were run.",
                forgeContent, fileContents);
        validatePatch(patch, context.rules(), List.of(), projectId);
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
                    "Proposed CI fix for merge request !" + mr.iid() + ".\n\n"
                            + patch.mrSummary(),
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
            return objectMapper.readTree(ModelJson.object(content));
        } catch (IOException exception) {
            throw new ModelOutputRejectedException("Fixing model returned invalid JSON", exception);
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
                explanation == null ? "" : explanation.trim());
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
        return parseChangeNodes(changesNode, baseContents, null);
    }

    /** Reads an issue-fix step's answer: changes, and assigned files it reports as needing no change. */
    private StepResult parseStepResult(JsonNode root, Map<String, String> baseContents, boolean noOpIsUnchanged) {
        if (!root.isObject()) {
            throw new ModelOutputRejectedException("Fixing model response must be a JSON object");
        }
        JsonNode changesNode = root.path("changes");
        Map<String, String> unchanged = new LinkedHashMap<>();
        List<StepChange> changes = changesNode.isArray() && !changesNode.isEmpty()
                ? parseChangeNodes(changesNode, baseContents, noOpIsUnchanged ? unchanged : null) : List.of();
        for (JsonNode node : root.path("unchanged")) {
            String path = textValue(node, "filePath");
            if (path == null || path.isBlank()) {
                throw new ModelOutputRejectedException("Every 'unchanged' entry needs a filePath");
            }
            String reason = textValue(node, "reason");
            reason = reason == null || reason.isBlank() ? "no reason given" : reason.strip();
            unchanged.put(path.strip().replace('\\', '/'),
                    reason.length() > MAX_UNCHANGED_REASON_CHARS
                            ? reason.substring(0, MAX_UNCHANGED_REASON_CHARS) : reason);
        }
        if (changes.isEmpty() && unchanged.isEmpty()) {
            throw new ModelOutputRejectedException("Fixing model response must include a non-empty 'changes' "
                    + "array, or list the assigned files that need no change under 'unchanged'");
        }
        return new StepResult(changes, unchanged);
    }

    /**
     * @param noOpFiles when not null, a file whose edits change nothing is added here (with the reason) instead
     *                  of being rejected
     */
    private List<StepChange> parseChangeNodes(JsonNode changesNode,
                                              Map<String, String> baseContents,
                                              Map<String, String> noOpFiles) {
        List<StepChange> changes = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        for (JsonNode node : changesNode) {
            String rawPath = textValue(node, "filePath");
            String action = textValue(node, "action");
            if (rawPath == null || action == null || !paths.add(rawPath.replace('\\', '/'))) {
                throw new ModelOutputRejectedException("Fixing model returned an invalid or duplicate file change");
            }
            String path = rawPath.replace('\\', '/');
            FileChange.Action parsedAction;
            try {
                String normalizedAction = action.trim().toUpperCase(Locale.ROOT);
                parsedAction = "MODIFY".equals(normalizedAction)
                        ? FileChange.Action.UPDATE
                        : FileChange.Action.valueOf(normalizedAction);
            } catch (IllegalArgumentException exception) {
                throw new ModelOutputRejectedException("Fixing model returned an unsupported file action", exception);
            }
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
                    String search = textValue(edit, "search");
                    if (search == null || search.isEmpty()) {
                        throw new ModelOutputRejectedException("Every edit for " + path
                                + " needs non-empty \"search\" text and a \"replace\" text");
                    }
                    String replace = textValue(edit, "replace");
                    edits.add(new EditBlock(search, replace == null ? "" : replace));
                }
                try {
                    String updated = EditBlockApplier.apply(current, edits);
                    changes.add(new StepChange(new FileChange(path, parsedAction, updated),
                            digest(edits.stream().map(editBlock -> editBlock.replace()).collect(
                                    java.util.stream.Collectors.joining("\n...\n")))));
                } catch (EditBlockApplier.NoChangeException exception) {
                    if (noOpFiles == null) {
                        throw new ModelOutputRejectedException(path + ": " + exception.getMessage(), exception);
                    }
                    noOpFiles.put(path, "the proposed edits did not change the file");
                } catch (EditBlockApplier.EditApplyException exception) {
                    throw new ModelOutputRejectedException(path + ": " + exception.getMessage(), exception);
                }
                continue;
            }
            if (parsedAction != FileChange.Action.DELETE && fileContent == null) {
                throw new ModelOutputRejectedException("Create and update changes require file content"
                        + (parsedAction == FileChange.Action.UPDATE ? " or edits" : ""));
            }
            changes.add(new StepChange(new FileChange(path, parsedAction, fileContent),
                    digest(fileContent == null ? "(deleted)" : fileContent)));
        }
        rejectBrokenJava(changes, baseContents);
        return changes;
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
            ensureNoSecrets(change.content(), projectId);
        }
        List<ConventionChecker.ForbiddenImport> forbiddenImports = rules.conventions().forbiddenImports()
                .stream()
                .map(forbidden -> new ConventionChecker.ForbiddenImport(
                        forbidden.pattern(), forbidden.reason()))
                .toList();
        List<DiffFile> generatedFiles = patch.changes().stream()
                .filter(change -> change.action() != FileChange.Action.DELETE && change.content() != null)
                .map(FixerService::asAddedFile)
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
        if (!guardrails.redact(generatedText, projectId).equals(generatedText)) {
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
        Matcher typeMatcher = DECLARED_TYPE.matcher(sourceText);
        while (typeMatcher.find() && paths.size() < limit) {
            paths.add(typeMatcher.group(1) + ".java");
        }
        Matcher referencedTypeMatcher = REFERENCED_TYPE.matcher(sourceText);
        while (referencedTypeMatcher.find() && paths.size() < limit) {
            String typeName = referencedTypeMatcher.group(1) == null
                    ? referencedTypeMatcher.group(2) : referencedTypeMatcher.group(1);
            paths.add(typeName + ".java");
        }
        Map<String, String> files = new LinkedHashMap<>();
        for (String path : paths) {
            scmPort.getFileContent(projectId, path, ref).ifPresent(file -> files.put(path, file));
        }
        return files;
    }

    private static DiffFile asAddedFile(FileChange change) {
        List<String> lines = change.content().lines().toList();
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

    private record FixPatch(List<FileChange> changes, String commitMessage, String mrSummary, String explanation) {}

    /** A generated change plus a short excerpt of its new text, shown to later steps for consistency. */
    private record StepChange(FileChange change, String digest) {}
}
