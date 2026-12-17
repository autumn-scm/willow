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
import com.willow.domain.model.FileChange;
import com.willow.domain.model.IssueDetails;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.service.ConventionChecker;
import com.willow.domain.service.RiskScorer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
            "mrSummary" or "explanation". Each change has "filePath", "action", and "content".
            The action must be exactly CREATE, UPDATE, or DELETE. Use UPDATE to modify an existing file;
            do not use MODIFY. CREATE and UPDATE require string content; DELETE may omit content.
            Do not return markdown fences or explanatory prose outside the JSON object.
            """.strip();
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
    private final int maxContextFiles;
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
                        @Value("${willow.fixer.max-context-files:8}") int maxContextFiles) {
        this(scmPort, rulesLoader, promptPipeline, guardrails, pipelineFixAttemptPort, objectMapper,
                botIdentity, failureNotifier, injectionGuard, maxContextFiles, Clock.systemUTC());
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
                new PromptInjectionGuard((p, t, c) -> {}), maxContextFiles, Clock.systemUTC());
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
                new PromptInjectionGuard((p, t, c) -> {}), maxContextFiles, clock);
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
                 int maxContextFiles,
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
        if (maxContextFiles < 0) {
            throw new IllegalArgumentException("maxContextFiles cannot be negative");
        }
        this.maxContextFiles = maxContextFiles;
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
        String repositoryFiles = loadRelevantFiles(
                task.projectId(), context.defaultBranch(), issueText + "\n" + acceptanceCriteria);
        String forgeContent = "Issue #" + issue.iid() + ": " + title
                + "\nDescription:\n" + description
                + "\nAcceptance criteria:\n" + acceptanceCriteria
                + "\nRelevant repository files:\n" + repositoryFiles;

        FixPatch patch = generatePatch(task.projectId(), context, UseCaseType.ISSUE_FIX, "gitlab_issue",
                "Implement the ready issue and its acceptance criteria. "
                        + "Return JSON with changes (filePath, action, content), commitMessage, and mrSummary. "
                        + "Make the smallest complete change; do not claim tests were run.",
                forgeContent);
        validatePatch(patch, rules, rules.review().excludedPaths(), task.projectId());

        String branchName = botIdentity.branch("issue-" + issue.iid() + "-"
                + BRANCH_TIMESTAMP.format(clock.instant()));
        scmPort.createBranch(task.projectId(), branchName, context.defaultBranch());
        scmPort.commitChanges(task.projectId(), branchName, patch.commitMessage(), patch.changes());
        String mrDescription = "Closes #" + issue.iid() + "\n\n" + patch.mrSummary();
        MergeRequestDetails createdMr = scmPort.createMergeRequest(task.projectId(), branchName,
                context.defaultBranch(), patch.mrSummary(), mrDescription,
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
                history.toString());
        validatePatch(patch, context.rules(), List.of(), task.projectId());
        if (patch.changes().stream().anyMatch(change -> !request.filePath().equals(change.filePath()))) {
            throw new IllegalArgumentException("Review-comment fixes may only change the reviewed file");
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
        for (DiffFile diff : diffs) {
            String path = filePath(diff);
            if (path == null || path.isBlank()) {
                continue;
            }
            scmPort.getFileContent(projectId, path, mr.sourceBranch()).ifPresent(content ->
                    files.append("\nFile ").append(path).append(":\n").append(content).append('\n'));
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
                forgeContent);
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
                                   String forgeContent) {
        ModelResponse response = promptPipeline.complete(new PromptInput(
                useCase, instructions + "\n\n" + PATCH_RESPONSE_CONTRACT,
                source, forgeContent, projectId,
                context.agentsMd(), true, 8_000, 0.1, "fixing"));
        return parsePatch(response.content());
    }

    private FixPatch parsePatch(String content) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Fixing model returned an empty patch");
        }
        try {
            JsonNode root = objectMapper.readTree(content);
            JsonNode changesNode = root.path("changes");
            if (!root.isObject() || !changesNode.isArray()) {
                throw new IllegalArgumentException(
                        "Fixing model response must include 'changes' as a JSON array");
            }
            if (changesNode.isEmpty()) {
                throw new IllegalArgumentException(
                        "Fixing model response returned an empty 'changes' array; at least one change is required");
            }
            List<FileChange> changes = new ArrayList<>();
            Set<String> paths = new HashSet<>();
            for (JsonNode node : changesNode) {
                String path = textValue(node, "filePath");
                String action = textValue(node, "action");
                String fileContent = textValue(node, "content");
                if (path == null || action == null || !paths.add(path.replace('\\', '/'))) {
                    throw new IllegalArgumentException("Fixing model returned an invalid or duplicate file change");
                }
                FileChange.Action parsedAction;
                try {
                    String normalizedAction = action.trim().toUpperCase(Locale.ROOT);
                    parsedAction = "MODIFY".equals(normalizedAction)
                            ? FileChange.Action.UPDATE
                            : FileChange.Action.valueOf(normalizedAction);
                } catch (IllegalArgumentException exception) {
                    throw new IllegalArgumentException("Fixing model returned an unsupported file action", exception);
                }
                if (parsedAction != FileChange.Action.DELETE && fileContent == null) {
                    throw new IllegalArgumentException("Create and update changes require file content");
                }
                changes.add(new FileChange(path.replace('\\', '/'), parsedAction, fileContent));
            }
            String commitMessage = textValue(root, "commitMessage");
            String mrSummary = textValue(root, "mrSummary");
            String explanation = textValue(root, "explanation");
            if (commitMessage == null || commitMessage.isBlank()) {
                String fallbackSubject = firstNonBlank(explanation, mrSummary);
                if (fallbackSubject == null) {
                    throw new IllegalArgumentException(
                            "Fixing model response must include a commitMessage or a non-empty explanation/mrSummary");
                }
                commitMessage = fallbackSubject.lines().findFirst().orElse("").trim();
                if (commitMessage.isBlank()) {
                    throw new IllegalArgumentException(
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
        } catch (IOException exception) {
            throw new IllegalArgumentException("Fixing model returned invalid JSON", exception);
        }
    }

    private void validatePatch(FixPatch patch,
                               RepositoryRules rules,
                               List<String> excludedPaths,
                               String projectId) {
        Set<String> normalizedPaths = new LinkedHashSet<>();
        for (FileChange change : patch.changes()) {
            String normalized = change.filePath().replace('\\', '/');
            List<String> pathSegments = List.of(normalized.split("/"));
            if (normalized.isBlank() || normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")
                    || normalized.chars().anyMatch(Character::isISOControl)
                    || pathSegments.stream().anyMatch(segment ->
                    segment.isBlank() || segment.equals(".") || segment.equals(".."))) {
                throw new IllegalArgumentException("Fixing model returned an unsafe repository path");
            }
            if (!normalizedPaths.add(normalized)) {
                throw new IllegalArgumentException("Fixing model returned duplicate repository paths");
            }
            if (!excludedPaths.isEmpty() && RiskScorer.matchesAny(excludedPaths, normalized)) {
                throw new IllegalArgumentException("Fixing model attempted to modify an excluded path: " + normalized);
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
            throw new IllegalArgumentException("Generated file violates forbidden import "
                    + violation.pattern() + ": " + violation.reason());
        }
        ensureNoSecrets(patch.commitMessage(), projectId);
        ensureNoSecrets(patch.mrSummary(), projectId);
        ensureNoSecrets(patch.explanation(), projectId);
    }

    private void ensureNoSecrets(String generatedText, String projectId) {
        if (!guardrails.redact(generatedText, projectId).equals(generatedText)) {
            throw new IllegalArgumentException("Fixing model generated content that contains a secret or PII");
        }
    }

    private String loadRelevantFiles(String projectId, String ref, String sourceText) {
        Set<String> paths = new LinkedHashSet<>();
        Matcher fileMatcher = FILE_REFERENCE.matcher(sourceText);
        while (fileMatcher.find() && paths.size() < maxContextFiles) {
            paths.add(fileMatcher.group());
        }
        Matcher typeMatcher = DECLARED_TYPE.matcher(sourceText);
        while (typeMatcher.find() && paths.size() < maxContextFiles) {
            paths.add(typeMatcher.group(1) + ".java");
        }
        Matcher referencedTypeMatcher = REFERENCED_TYPE.matcher(sourceText);
        while (referencedTypeMatcher.find() && paths.size() < maxContextFiles) {
            String typeName = referencedTypeMatcher.group(1) == null
                    ? referencedTypeMatcher.group(2) : referencedTypeMatcher.group(1);
            paths.add(typeName + ".java");
        }
        StringBuilder repositoryFilesContent = new StringBuilder();
        for (String path : paths) {
            scmPort.getFileContent(projectId, path, ref).ifPresent(file -> repositoryFilesContent.append("\nFile ")
                    .append(path).append(":\n").append(file).append('\n'));
        }
        return repositoryFilesContent.isEmpty() ? "No explicitly referenced repository files were found."
                : repositoryFilesContent.toString();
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
}
