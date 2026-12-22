package com.willow.application.usecase;

import com.willow.application.port.out.PipelineFixAttemptPort;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.EvidenceService;
import com.willow.application.service.GuardrailsService;
import com.willow.application.service.PromptInjectionGuard;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.UseCaseFailureNotifier;
import com.willow.application.service.WebhookTask;
import com.willow.application.service.WebhookTaskHandler;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.service.DeterministicLogParser;
import com.willow.domain.service.DeterministicLogParser.FailureCategory;
import com.willow.domain.service.DeterministicLogParser.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@ConditionalOnMissingBean(name = "pipelineFixHandler")
public class PipelineFixService implements WebhookTaskHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(PipelineFixService.class);
    private static final int MAX_EXTRACTED_LOG_LENGTH = 3_999;
    private static final Pattern MERGE_REQUEST_REF = Pattern.compile(
            "^refs/merge-requests/([0-9]+)/(?:head|merge)$");

    private final ScmPort scmPort;
    private final RulesLoaderService rulesLoader;
    private final PromptPipeline promptPipeline;
    private final FixerService fixerService;
    private final PipelineFixAttemptPort attemptPort;
    private final DeterministicLogParser logParser;
    private final int maxFixAttempts;
    private final BotIdentity botIdentity;
    private final UseCaseFailureNotifier failureNotifier;
    private final PromptInjectionGuard injectionGuard;
    private final EvidenceService evidence;

    public PipelineFixService(ScmPort scmPort,
                              RulesLoaderService rulesLoader,
                              PromptPipeline promptPipeline,
                              FixerService fixerService,
                              PipelineFixAttemptPort attemptPort,
                              BotIdentity botIdentity,
                              @Value("${willow.budgets.max-pipeline-fix-attempts:2}") int maxFixAttempts) {
        this(scmPort, rulesLoader, promptPipeline, fixerService, attemptPort,
                botIdentity, new DeterministicLogParser(),
                new UseCaseFailureNotifier(scmPort, new GuardrailsService((p, t, c) -> {}), botIdentity),
                new PromptInjectionGuard((p, t, c) -> {}), maxFixAttempts);
    }

    @Autowired
    public PipelineFixService(ScmPort scmPort,
                              RulesLoaderService rulesLoader,
                              PromptPipeline promptPipeline,
                              FixerService fixerService,
                              PipelineFixAttemptPort attemptPort,
                              BotIdentity botIdentity,
                              UseCaseFailureNotifier failureNotifier,
                              PromptInjectionGuard injectionGuard,
                              @Value("${willow.budgets.max-pipeline-fix-attempts:2}") int maxFixAttempts) {
        this(scmPort, rulesLoader, promptPipeline, fixerService, attemptPort,
                botIdentity, new DeterministicLogParser(), failureNotifier, injectionGuard, maxFixAttempts);
    }

    PipelineFixService(ScmPort scmPort,
                      RulesLoaderService rulesLoader,
                      PromptPipeline promptPipeline,
                      FixerService fixerService,
                      PipelineFixAttemptPort attemptPort,
                      BotIdentity botIdentity,
                      DeterministicLogParser logParser,
                      int maxFixAttempts) {
        this(scmPort, rulesLoader, promptPipeline, fixerService, attemptPort,
                botIdentity, logParser,
                new UseCaseFailureNotifier(scmPort, new GuardrailsService((p, t, c) -> {}), botIdentity),
                new PromptInjectionGuard((p, t, c) -> {}), maxFixAttempts);
    }

    PipelineFixService(ScmPort scmPort,
                      RulesLoaderService rulesLoader,
                      PromptPipeline promptPipeline,
                      FixerService fixerService,
                      PipelineFixAttemptPort attemptPort,
                      BotIdentity botIdentity,
                      DeterministicLogParser logParser,
                      UseCaseFailureNotifier failureNotifier,
                      PromptInjectionGuard injectionGuard,
                      int maxFixAttempts) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.rulesLoader = Objects.requireNonNull(rulesLoader, "rulesLoader must not be null");
        this.promptPipeline = Objects.requireNonNull(promptPipeline, "promptPipeline must not be null");
        this.fixerService = Objects.requireNonNull(fixerService, "fixerService must not be null");
        this.attemptPort = Objects.requireNonNull(attemptPort, "attemptPort must not be null");
        this.botIdentity = Objects.requireNonNull(botIdentity, "botIdentity must not be null");
        this.logParser = Objects.requireNonNull(logParser, "logParser must not be null");
        this.failureNotifier = Objects.requireNonNull(failureNotifier, "failureNotifier must not be null");
        this.injectionGuard = Objects.requireNonNull(injectionGuard, "injectionGuard must not be null");
        if (maxFixAttempts < 0) {
            throw new IllegalArgumentException("maxFixAttempts cannot be negative");
        }
        this.maxFixAttempts = maxFixAttempts;
        this.evidence = new EvidenceService(scmPort, botIdentity);
    }

    @Override
    public UseCaseType useCase() {
        return UseCaseType.PIPELINE_FIX;
    }

    @Override
    public RunStatus handle(WebhookTask task) {
        Objects.requireNonNull(task, "task must not be null");
        if (task.useCase() != UseCaseType.PIPELINE_FIX) {
            throw new IllegalArgumentException("PipelineFixService cannot handle " + task.useCase());
        }
        String mrIid = task.attributes().get("mergeRequestIid");
        String pipelineId = task.attributes().get("pipelineId");
        if (pipelineId == null || pipelineId.isBlank()) {
            throw new IllegalArgumentException("Pipeline task must include pipelineId");
        }
        if (mrIid == null || mrIid.isBlank()) {
            String pipelineRef = task.attributes().get("pipelineRef");
            if (pipelineRef == null || pipelineRef.isBlank()) {
                throw new IllegalArgumentException(
                        "Pipeline task must include mergeRequestIid or pipelineRef");
            }
            String sourceBranch = pipelineRef.startsWith("refs/heads/")
                    ? pipelineRef.substring("refs/heads/".length())
                    : pipelineRef;
            Matcher mergeRequestRef = MERGE_REQUEST_REF.matcher(pipelineRef);
            mrIid = mergeRequestRef.matches()
                    ? mergeRequestRef.group(1)
                    : scmPort.findOpenMergeRequestIidBySourceBranch(task.projectId(), sourceBranch).orElse(null);
            if (mrIid == null) {
                LOGGER.info("Pipeline failure skipped (no open MR for pipeline branch): projectId={}, "
                                + "pipeline={}, branch={}",
                        task.projectId(), pipelineId, sourceBranch);
                return RunStatus.SKIPPED;
            }
            if (RunBudgetContext.CURRENT.isBound()) {
                RunBudgetContext.CURRENT.get().resolveMergeRequest(mrIid);
            }
        }

        try {
            evidence.refreshCi(task.projectId(), mrIid, pipelineId);
        } catch (RuntimeException exception) {
            LOGGER.warn("Could not update the evidence block: projectId={}, mr=!{}, pipeline={}",
                    task.projectId(), mrIid, pipelineId, exception);
        }
        if ("success".equals(task.attributes().get("pipelineStatus"))) {
            return RunStatus.SKIPPED;
        }

        long attempts;
        String extractedLogs;
        boolean autoFixTriggered = false;
        try {
            RepositoryContext context = rulesLoader.load(task.projectId());
            RepositoryRules rules = context.rules();
            if (!rules.enabledUseCases().pipelineFix()) {
                LOGGER.info("Pipeline fix skipped (disabled in repository rules): projectId={}, mr=!{}, pipeline={}",
                        task.projectId(), mrIid, pipelineId);
                return RunStatus.SKIPPED;
            }
            MergeRequestDetails mr = scmPort.getMergeRequest(task.projectId(), mrIid);
            if (mr.sourceBranch() != null && scmPort.hasOpenMergeRequestTargeting(
                    task.projectId(), mr.sourceBranch(), botIdentity.branch("pipeline-fix-"))) {
                LOGGER.info("Pipeline failure skipped (a pipeline-fix proposal is already open on this merge "
                                + "request): projectId={}, mr=!{}, pipeline={}",
                        task.projectId(), mrIid, pipelineId);
                return RunStatus.SKIPPED;
            }
            List<String> failedJobIds = scmPort.getFailedJobIdsForPipeline(task.projectId(), pipelineId);
            List<Result> failures = new ArrayList<>();
            for (String jobId : failedJobIds) {
                failures.add(logParser.parse(scmPort.getPipelineJobLog(task.projectId(), jobId)));
            }
            FailureCategory category = primaryCategory(failures);
            extractedLogs = combineSummaries(failures);

            ModelResponse response = promptPipeline.complete(new PromptInput(
                    UseCaseType.PIPELINE_FIX,
                    "Summarize the root cause of this GitLab pipeline failure concisely. "
                            + "Use only the deterministic failure excerpts provided; do not infer missing details.",
                    "gitlab_pipeline_failure",
                    summaryPromptContent(injectionGuard.neutralize(mr.title(), task.projectId()),
                            pipelineId, extractedLogs),
                    task.projectId(),
                    "",
                    false,
                    512,
                    0.1,
                    "pipeline-summary"));
            if (response.content() == null || response.content().isBlank()) {
                throw new IllegalArgumentException("Pipeline summary model returned an empty response");
            }
            postOrUpdateSummary(task.projectId(), mrIid, pipelineId, response.content().trim());

            boolean eligibleBranch = mr.sourceBranch() != null
                    && mr.sourceBranch().startsWith(botIdentity.slug() + "/");
            String autoFixLabel = botIdentity.label("auto-fix-ci");
            boolean eligibleLabel = mr.labels().stream()
                    .anyMatch(label -> label != null && autoFixLabel.equalsIgnoreCase(label));
            attempts = attemptPort.countAttempts(task.projectId(), mrIid);
            boolean eligibleCategory = category == FailureCategory.COMPILATION_ERROR
                    || category == FailureCategory.TEST_FAILURE;
            if ((eligibleBranch || eligibleLabel) && attempts < maxFixAttempts && eligibleCategory) {
                autoFixTriggered = attemptPort.claimAttempt(task.projectId(), mrIid, maxFixAttempts);
            }
            LOGGER.info("Pipeline failure summarized: projectId={}, mr=!{}, pipeline={}, failedJobs={}, "
                            + "category={}, sourceBranchEligible={}, labelEligible={} (label={}), "
                            + "fixAttempts={}/{}, autoFixTriggered={}",
                    task.projectId(), mrIid, pipelineId, failedJobIds.size(), category, eligibleBranch,
                    eligibleLabel, autoFixLabel, attempts, maxFixAttempts, autoFixTriggered);
        } catch (RuntimeException exception) {
            failureNotifier.notifyMergeRequestFailure(
                    task.projectId(), mrIid, "summarize pipeline #" + pipelineId + " failure", exception);
            throw exception;
        }
        if (autoFixTriggered) {
            return fixerService.fixPipelineFailure(
                    task.projectId(), mrIid, pipelineId, Math.toIntExact(attempts + 1), extractedLogs);
        }
        return RunStatus.COMPLETED;
    }

    /**
     * One summary comment per merge request: a later failed pipeline replaces its text, so the thread does not
     * collect several summaries that disagree about which failure is current.
     */
    private void postOrUpdateSummary(String projectId, String mrIid, String pipelineId, String summary) {
        String marker = botIdentity.marker("pipeline-summary");
        String body = marker + "\n### " + botIdentity.name() + " pipeline failure summary (pipeline #"
                + pipelineId + ")\n\n" + summary;
        String existingNoteId = null;
        try {
            existingNoteId = scmPort.getMergeRequestDiscussions(projectId, mrIid).stream()
                    .filter(thread -> thread.body() != null && thread.body().contains(marker)
                            && thread.noteId() != null && !thread.noteId().isBlank())
                    .map(thread -> thread.noteId())
                    .findFirst().orElse(null);
        } catch (RuntimeException exception) {
            LOGGER.warn("Existing pipeline summary unavailable, posting a new one: projectId={}, mr=!{}",
                    projectId, mrIid);
        }
        if (existingNoteId != null) {
            scmPort.updateMergeRequestComment(projectId, mrIid, existingNoteId, body);
        } else {
            scmPort.postMergeRequestComment(projectId, mrIid, body);
        }
    }

    private static FailureCategory primaryCategory(List<Result> results) {
        if (results.stream().anyMatch(result -> result.category() == FailureCategory.COMPILATION_ERROR)) {
            return FailureCategory.COMPILATION_ERROR;
        }
        if (results.stream().anyMatch(result -> result.category() == FailureCategory.TEST_FAILURE)) {
            return FailureCategory.TEST_FAILURE;
        }
        if (results.stream().anyMatch(result -> result.category() == FailureCategory.OTHER_FAILURE)) {
            return FailureCategory.OTHER_FAILURE;
        }
        return FailureCategory.NONE;
    }

    private static String combineSummaries(List<Result> results) {
        if (results.isEmpty()) {
            return "Failure category: NONE\nGitLab reported failed jobs but returned no failed job identifiers.";
        }
        StringBuilder summary = new StringBuilder();
        for (Result result : results) {
            String next = "\n" + result.summary();
            if (summary.length() + next.length() >= MAX_EXTRACTED_LOG_LENGTH) {
                int remaining = MAX_EXTRACTED_LOG_LENGTH - summary.length();
                if (remaining > 0) {
                    summary.append(next, 0, remaining);
                }
                break;
            }
            summary.append(next);
        }
        return summary.toString().strip();
    }

    private static String summaryPromptContent(String title, String pipelineId, String extractedLogs) {
        String header = "Merge request: " + bounded(valueOrEmpty(title), 256)
                + "\nPipeline: " + bounded(pipelineId, 128) + "\n";
        int remaining = Math.max(0, MAX_EXTRACTED_LOG_LENGTH - header.length());
        return header + extractedLogs.substring(0, Math.min(remaining, extractedLogs.length()));
    }

    private static String bounded(String value, int maximumLength) {
        return value.length() <= maximumLength ? value : value.substring(0, maximumLength);
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }
}
