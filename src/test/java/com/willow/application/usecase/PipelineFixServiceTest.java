package com.willow.application.usecase;

import com.willow.application.port.out.PipelineFixAttemptPort;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.WebhookTask;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PipelineFixServiceTest {

    private final ScmPort scmPort = mock(ScmPort.class);
    private final RulesLoaderService rulesLoader = mock(RulesLoaderService.class);
    private final PromptPipeline promptPipeline = mock(PromptPipeline.class);
    private final FixerService fixerService = mock(FixerService.class);
    private final PipelineFixAttemptPort attemptPort = mock(PipelineFixAttemptPort.class);
    private final PipelineFixService service = new PipelineFixService(
            scmPort, rulesLoader, promptPipeline, fixerService, attemptPort,
            new BotIdentity("Team Helper"), 2);

    @Test
    void parsesLogsBeforeSummaryAndHandsEligibleFixToFixer() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "7"))
                .thenReturn(mr("team-helper/issue-3-123", List.of()));
        when(scmPort.getFailedJobIdsForPipeline("project", "700")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1")).thenReturn(
                "UNRELATED_RAW_LOG_MARKER\n[ERROR] src/main/java/App.java:[18,4] cannot find symbol\n"
                        + "additional raw context");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("Compilation failed because App.java references a missing symbol.",
                        "test", "summary", 10, 20, 0, 1));
        when(attemptPort.countAttempts("project", "7")).thenReturn(0L);
        when(attemptPort.claimAttempt("project", "7", 2)).thenReturn(true);
        when(fixerService.fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("7"), org.mockito.ArgumentMatchers.eq("700"),
                org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.contains("COMPILATION_ERROR"))).thenReturn(RunStatus.COMPLETED);

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(scmPort).postMergeRequestComment("project", "7",
                "<!-- team-helper-pipeline-summary -->\n### Team Helper pipeline failure summary (pipeline #700)"
                        + "\n\nCompilation failed because App.java references a missing symbol.");
        verify(fixerService).fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("7"), org.mockito.ArgumentMatchers.eq("700"),
                org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.contains("COMPILATION_ERROR"));
        verify(attemptPort).claimAttempt("project", "7", 2);
        ArgumentCaptor<PromptInput> prompt = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline).complete(prompt.capture());
        assertThat(prompt.getValue().modelRoute()).isEqualTo("pipeline-summary");
        assertThat(prompt.getValue().forgeContent()).contains("COMPILATION_ERROR", "cannot find symbol")
                .doesNotContain("UNRELATED_RAW_LOG_MARKER", "additional raw context")
                .hasSizeLessThan(4_000);
    }

    @Test
    void doesNotAutoFixAfterTheAttemptLimit() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr("feature/ordinary", List.of()));
        when(scmPort.getFailedJobIdsForPipeline("project", "700")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1")).thenReturn(
                "Tests run: 3, Failures: 1\norg.opentest4j.AssertionFailedError: expected true");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("One test failed.", "test", "summary", 10, 20, 0, 1));
        when(attemptPort.countAttempts("project", "7")).thenReturn(2L);

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(scmPort).postMergeRequestComment(any(), any(), any());
        verify(fixerService, never()).fixPipelineFailure(any(), any(), any(), anyInt(), any());
        verify(attemptPort, never()).claimAttempt(any(), any(), anyInt());
    }

    @Test
    void summaryOnlyPipelineRunDoesNotConsumeAnAutoFixAttempt() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "7"))
                .thenReturn(mr("feature/ordinary", List.of()));
        when(scmPort.getFailedJobIdsForPipeline("project", "700")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1")).thenReturn(
                "[ERROR] src/main/java/App.java:[18,4] cannot find symbol");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("A compilation issue was found.", "test", "summary", 10, 20, 0, 1));

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(fixerService, never()).fixPipelineFailure(any(), any(), any(), anyInt(), any());
        verify(attemptPort, never()).claimAttempt(any(), any(), anyInt());
    }

    @Test
    void autoFixLabelAllowsBoundedTestFailureHandoff() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "7"))
                .thenReturn(mr("feature/ordinary", List.of("team-helper::auto-fix-ci")));
        when(scmPort.getFailedJobIdsForPipeline("project", "700")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1")).thenReturn(
                "Tests run: 3, Failures: 1\norg.opentest4j.AssertionFailedError: expected true");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("One test failed.", "test", "summary", 10, 20, 0, 1));
        when(attemptPort.countAttempts("project", "7")).thenReturn(1L);
        when(attemptPort.claimAttempt("project", "7", 2)).thenReturn(true);
        when(fixerService.fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("7"), org.mockito.ArgumentMatchers.eq("700"),
                org.mockito.ArgumentMatchers.eq(2), any())).thenReturn(RunStatus.COMPLETED);

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(fixerService).fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("7"), org.mockito.ArgumentMatchers.eq("700"),
                org.mockito.ArgumentMatchers.eq(2), any());
        verify(attemptPort).claimAttempt("project", "7", 2);
    }

    @Test
    void branchPipelineWithoutMergeRequestMetadataResolvesTheProposalAndRetries() {
        String sourceBranch = "team-helper/pipeline-fix-7-700";
        when(scmPort.findOpenMergeRequestIidBySourceBranch("project", sourceBranch))
                .thenReturn(Optional.of("12"));
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "12"))
                .thenReturn(mr(sourceBranch, List.of("team-helper::auto-fix-ci")));
        when(scmPort.getFailedJobIdsForPipeline("project", "701")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1")).thenReturn(
                "[ERROR] src/main/java/App.java:[18,4] cannot find symbol");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("A compilation issue remains.", "test", "summary", 10, 20, 0, 1));
        when(attemptPort.countAttempts("project", "12")).thenReturn(1L);
        when(attemptPort.claimAttempt("project", "12", 2)).thenReturn(true);
        when(fixerService.fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("12"), org.mockito.ArgumentMatchers.eq("701"),
                org.mockito.ArgumentMatchers.eq(2), any())).thenReturn(RunStatus.COMPLETED);

        assertThat(service.handle(branchPipelineTask(sourceBranch))).isEqualTo(RunStatus.COMPLETED);

        verify(scmPort).findOpenMergeRequestIidBySourceBranch("project", sourceBranch);
        verify(attemptPort).claimAttempt("project", "12", 2);
        verify(fixerService).fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("12"), org.mockito.ArgumentMatchers.eq("701"),
                org.mockito.ArgumentMatchers.eq(2), any());
    }

    @Test
    void mergeRequestPipelineRefResolvesItsMergeRequestIid() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "12"))
                .thenReturn(mr("team-helper/pipeline-fix-7-700", List.of("team-helper::auto-fix-ci")));
        when(scmPort.getFailedJobIdsForPipeline("project", "701")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1")).thenReturn(
                "[ERROR] src/main/java/App.java:[18,4] cannot find symbol");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("A compilation issue remains.", "test", "summary", 10, 20, 0, 1));
        when(attemptPort.countAttempts("project", "12")).thenReturn(1L);
        when(attemptPort.claimAttempt("project", "12", 2)).thenReturn(true);
        when(fixerService.fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("12"), org.mockito.ArgumentMatchers.eq("701"),
                org.mockito.ArgumentMatchers.eq(2), any())).thenReturn(RunStatus.COMPLETED);

        assertThat(service.handle(branchPipelineTask("refs/merge-requests/12/head")))
                .isEqualTo(RunStatus.COMPLETED);

        verify(scmPort, org.mockito.Mockito.atLeastOnce()).getMergeRequest("project", "12");
        verify(scmPort, never()).findOpenMergeRequestIidBySourceBranch(any(), any());
        verify(fixerService).fixPipelineFailure(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("12"), org.mockito.ArgumentMatchers.eq("701"),
                org.mockito.ArgumentMatchers.eq(2), any());
    }

    @Test
    void postsMergeRequestFeedbackWhenPipelineSummaryModelFails() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr("feature/ordinary", List.of()));
        when(scmPort.getFailedJobIdsForPipeline("project", "700")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1")).thenReturn("[ERROR] cannot find symbol");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("   ", "test", "summary", 10, 0, 0, 1));

        assertThatThrownBy(() -> service.handle(task()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty response");

        verify(scmPort).postMergeRequestComment("project", "7",
                "Team Helper was not able to summarize pipeline #700 failure due to: "
                        + "Pipeline summary model returned an empty response");
    }

    @Test
    void doesNotDuplicateFailureFeedbackWhenFixerThrowsAfterSummaryPosted() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "7"))
                .thenReturn(mr("team-helper/issue-3-123", List.of()));
        when(scmPort.getFailedJobIdsForPipeline("project", "700")).thenReturn(List.of("job-1"));
        when(scmPort.getPipelineJobLog("project", "job-1"))
                .thenReturn("[ERROR] src/main/java/App.java:[18,4] cannot find symbol");
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("Missing symbol.", "test", "summary", 10, 20, 0, 1));
        when(attemptPort.countAttempts("project", "7")).thenReturn(0L);
        when(attemptPort.claimAttempt("project", "7", 2)).thenReturn(true);
        when(fixerService.fixPipelineFailure(any(), any(), any(), anyInt(), any()))
                .thenThrow(new IllegalArgumentException("Fixing model returned invalid JSON"));

        assertThatThrownBy(() -> service.handle(task()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid JSON");

        // Only the summary comment was posted by PipelineFixService; FixerService owns fix failure feedback.
        verify(scmPort).postMergeRequestComment("project", "7",
                "<!-- team-helper-pipeline-summary -->\n### Team Helper pipeline failure summary (pipeline #700)"
                        + "\n\nMissing symbol.");
    }

    private RepositoryContext context() {
        return new RepositoryContext("main", RepositoryRules.defaults(), "");
    }

    @Test
    void skipsSummaryAndFixWhileAPipelineFixProposalIsOpenOnTheMergeRequest() {
        when(rulesLoader.load("project")).thenReturn(context());
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr("willow/issue-4-x", List.of()));
        when(scmPort.hasOpenMergeRequestTargeting("project", "willow/issue-4-x", "team-helper/pipeline-fix-"))
                .thenReturn(true);

        assertThat(service.handle(task())).isEqualTo(RunStatus.SKIPPED);

        verify(promptPipeline, never()).complete(any(PromptInput.class));
        verify(scmPort, never()).postMergeRequestComment(any(), any(), any());
        verify(fixerService, never()).fixPipelineFailure(any(), any(), any(), anyInt(), any());
    }

    private static MergeRequestDetails mr(String sourceBranch, List<String> labels) {
        return new MergeRequestDetails("id", "7", "project", "Build fix", "Description",
                sourceBranch, "main", "head", "base", false, "alice", labels, "opened", "mr-url");
    }

    private static WebhookTask task() {
        return new WebhookTask(UseCaseType.PIPELINE_FIX, "project", "PIPELINE", "7",
                "gitlab:project:mr:7", Map.of("mergeRequestIid", "7", "pipelineId", "700"));
    }

    private static WebhookTask branchPipelineTask(String pipelineRef) {
        return new WebhookTask(UseCaseType.PIPELINE_FIX, "project", "PIPELINE", "701",
                "gitlab:project:pipeline:701",
                Map.of("pipelineId", "701", "pipelineRef", pipelineRef));
    }
}
