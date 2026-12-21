package com.willow.application.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.WebhookTask;
import com.willow.domain.model.DiffFile;
import com.willow.domain.model.IssueDetails;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.port.out.TrackerPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewServiceTest {

    private final ScmPort scmPort = mock(ScmPort.class);
    private final TrackerPort trackerPort = mock(TrackerPort.class);
    private final RulesLoaderService rulesLoader = mock(RulesLoaderService.class);
    private final PromptPipeline promptPipeline = mock(PromptPipeline.class);
    private final ReviewService service = new ReviewService(
            scmPort, trackerPort, rulesLoader, promptPipeline, new ObjectMapper(),
            new BotIdentity("Team Helper"));

    @Test
    void draftMergeRequestIsSkippedWithoutReviewCalls() {
        MergeRequestDetails mr = mr(false);
        MergeRequestDetails draft = new MergeRequestDetails(
                mr.id(), mr.iid(), mr.projectId(), mr.title(), mr.description(), mr.sourceBranch(),
                mr.targetBranch(), mr.headSha(), mr.baseSha(), true, mr.authorUsername(),
                mr.labels(), mr.state(), mr.webUrl());
        when(scmPort.getMergeRequest("project", "7")).thenReturn(draft);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(rulesLoader.load("project")).thenReturn(context(new RepositoryRules(
                1, null, null,
                new RepositoryRules.Review(true, List.of(), List.of(), 8, 0.75),
                null, null)));

        assertThat(service.handle(task())).isEqualTo(RunStatus.SKIPPED);
        verify(scmPort, never()).updateMergeRequest(any(), any(), any(), any(), any());
        verify(promptPipeline, never()).complete(any(PromptInput.class));
    }

    @Test
    void appliesRiskLabelAndPostsDeterministicForbiddenImportComment() {
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr(false));
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -1 +1,2 @@\n+import sun.misc.Unsafe;\n+class App {}", 121, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        RepositoryRules rules = rulesWithReviewAndDiff(diff);
        when(rulesLoader.load("project")).thenReturn(context(rules));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("**What**\nTest\n\n**Why**\nReview\n\n**Risks**\nLow\n\n"
                        + "**Test Evidence**\nNone",
                        "test", "summary", 10, 20, 0, 1),
                new ModelResponse("[]", "test", "review", 10, 20, 0, 1));

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(scmPort).updateMergeRequest("project", "7", "MR description",
                List.of("risk::medium"), List.of());
        verify(scmPort).postInlineDiffComment(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("7"), org.mockito.ArgumentMatchers.eq("head"),
                org.mockito.ArgumentMatchers.eq("base"), org.mockito.ArgumentMatchers.eq("base"),
                org.mockito.ArgumentMatchers.eq("src/App.java"), org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.contains("sun.misc.Unsafe"));
        ArgumentCaptor<PromptInput> prompts = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline, times(2)).complete(prompts.capture());
        assertThat(prompts.getAllValues().stream().map(prompt -> prompt.modelRoute()).toList())
                .containsExactly("summary", "review-standard");
    }

    @Test
    void doesNotRemoveRiskLabelWhenItStillMatchesTheComputedRisk() {
        MergeRequestDetails mr = new MergeRequestDetails(
                "id", "7", "project", "Improve security", "MR description",
                "feature", "main", "head", "base", false, "author",
                List.of("risk::high"), "opened", "url");
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr);
        DiffFile diff = new DiffFile("src/security/Auth.java", "src/security/Auth.java",
                false, false, false, "@@ -1 +1 @@\n+class Auth {}", 1, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("Summary", "test", "summary", 1, 1, 0, 1),
                new ModelResponse("{\"findings\":[]}", "test", "review", 1, 1, 0, 1));

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(scmPort).updateMergeRequest("project", "7", "MR description",
                List.of("risk::high"), List.of());
    }

    @Test
    void summaryPromptLeavesTestClaimsToTheEvidenceBlock() {
        String evidenceBlock = "<!-- team-helper-evidence -->\n### Evidence\n- **Tests:** 12 run, 11 passed, 1 failed\n"
                + "<!-- /team-helper-evidence -->";
        MergeRequestDetails mr = new MergeRequestDetails(
                "id", "7", "project", "Improve security", "Closes #4\n\n" + evidenceBlock,
                "feature", "main", "head", "base", false, "author", List.of(), "opened", "url");
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr);
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -1 +1 @@\n+class App {}", 1, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("**What**\nX", "test", "summary", 1, 1, 0, 1),
                new ModelResponse("[]", "test", "review", 1, 1, 0, 1));

        service.handle(task());

        ArgumentCaptor<PromptInput> prompts = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline, times(2)).complete(prompts.capture());
        PromptInput summary = prompts.getAllValues().getFirst();
        assertThat(summary.systemInstructions()).contains("What, Why, Risks.").doesNotContain("Test Evidence");
        assertThat(summary.forgeContent()).contains("Closes #4").doesNotContain("11 passed");
        verify(scmPort).updateMergeRequest(org.mockito.ArgumentMatchers.eq("project"),
                org.mockito.ArgumentMatchers.eq("7"),
                org.mockito.ArgumentMatchers.argThat(text -> text != null && text.contains("11 passed")
                        && text.contains("**What**")),
                org.mockito.ArgumentMatchers.eq(List.of()), org.mockito.ArgumentMatchers.eq(List.of()));
    }

    @Test
    void summaryMarkerPreventsSecondSummaryButAllowsAiReview() {
        MergeRequestDetails mr = new MergeRequestDetails(
                "id", "7", "project", "Fix imports", "Text\n\n<!-- team-helper-summary -->",
                "feature", "main", "head", "base", "start", false,
                "author", List.of(), "opened", "url");
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr);
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -10,1 +10,2 @@\n+class App {}", 1, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(new ModelResponse("""
                [{
                  "filePath": "src/App.java",
                  "newLine": 10,
                  "severity": "BUG",
                  "confidence": 0.9,
                  "comment": "A concrete issue"
                }]
                """, "test", "review", 20, 30, 0, 1));

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        ArgumentCaptor<PromptInput> prompt = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline).complete(prompt.capture());
        assertThat(prompt.getValue().useCase()).isEqualTo(UseCaseType.MR_REVIEW);
        assertThat(prompt.getValue().modelRoute()).isEqualTo("review-standard");
        assertThat(prompt.getValue().forgeContent()).contains("[new line 10] class App {}");
        assertThat(prompt.getValue().systemInstructions())
                .contains("Never estimate or offset line numbers.");
        verify(scmPort).postInlineDiffComment("project", "7", "head", "base", "start",
                "src/App.java", 10, "A concrete issue");
    }

    @Test
    void deduplicatesRepeatedAiFindingsWithinAReviewResponse() {
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr(false));
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -10,1 +10,3 @@\n+class App {}\n+return null;", 2, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("Summary", "test", "summary", 1, 1, 0, 1),
                new ModelResponse("""
                        {"findings":[
                          {"filePath":"src/App.java","newLine":10,"severity":"BUG",
                           "confidence":0.99,"comment":"The null check is missing."},
                          {"filePath":"src/App.java","newLine":11,"severity":"BUG",
                           "confidence":0.98,"comment":"The null   check is missing."},
                          {"filePath":"src/App.java","newLine":11,"severity":"BUG",
                           "confidence":0.97,"comment":"A distinct issue."}
                        ]}
                        """, "test", "review", 1, 1, 0, 1));

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(scmPort).postInlineDiffComment("project", "7", "head", "base", "base",
                "src/App.java", 10, "The null check is missing.");
        verify(scmPort).postInlineDiffComment("project", "7", "head", "base", "base",
                "src/App.java", 11, "A distinct issue.");
    }

    @Test
    void ignoresAiFindingsOutsideTheMergeRequestDiffPosition() {
        MergeRequestDetails mr = new MergeRequestDetails(
                "id", "7", "project", "Fix", "<!-- team-helper-summary -->",
                "feature", "main", "head", "base", false, "author", List.of(), "opened", "url");
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr);
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -9,0 +10,1 @@\n+class App {}", 1, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(new ModelResponse("""
                {"findings":[{"filePath":"src/App.java","newLine":11,"severity":"BUG",
                  "confidence":0.99,"comment":"This position is outside the diff."}]}
                """, "test", "review", 1, 1, 0, 1));

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        verify(scmPort, never()).postInlineDiffComment(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void postsMergeRequestFeedbackWhenReviewModelReturnsInvalidJson() {
        MergeRequestDetails mr = new MergeRequestDetails(
                "id", "7", "project", "Fix", "<!-- team-helper-summary -->",
                "feature", "main", "head", "base", false, "author", List.of(), "opened", "url");
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr);
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -9,0 +10,1 @@\n+class App {}", 1, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("not json", "test", "review", 1, 1, 0, 1));

        assertThatThrownBy(() -> service.handle(task()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid JSON");

        verify(scmPort).postMergeRequestComment("project", "7",
                "Team Helper was not able to complete the merge request review due to: "
                        + "Review model returned invalid JSON");
    }

    @Test
    void postsMergeRequestFeedbackWhenSummaryModelFails() {
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr(false));
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -9,0 +10,1 @@\n+class App {}", 1, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class)))
                .thenThrow(new IllegalStateException("Local Ollama unavailable"));

        assertThatThrownBy(() -> service.handle(task()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Local Ollama unavailable");

        verify(scmPort).postMergeRequestComment("project", "7",
                "Team Helper was not able to complete the merge request review due to: "
                        + "Local Ollama unavailable");
    }

    @Test
    void reviewPromptCarriesLinkedIssueCriteriaAndTestEvidence() {
        MergeRequestDetails mr = new MergeRequestDetails(
                "id", "7", "project", "Improve App", "Closes #12\n\n<!-- team-helper-summary -->",
                "feature", "main", "head", "base", false, "author",
                List.of(), "opened", "url");
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr);
        DiffFile diff = new DiffFile("src/App.java", "src/App.java", false, false, false,
                "@@ -1 +1,2 @@\n+class App {}", 1, 0);
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(diff));
        when(scmPort.getIssue("project", "12")).thenReturn(new IssueDetails(
                "1", "12", "project", "Add App", "Intro\n\n## Acceptance Criteria\n- App exists\n\n## Notes\nx",
                "author", List.of(), "opened", "url"));
        when(rulesLoader.load("project")).thenReturn(context(rulesWithReviewAndDiff(diff)));
        when(trackerPort.isEnabled()).thenReturn(false);
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse("[]", "test", "review", 1, 1, 0, 1));

        assertThat(service.handle(task())).isEqualTo(RunStatus.COMPLETED);

        ArgumentCaptor<PromptInput> prompt = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline).complete(prompt.capture());
        assertThat(prompt.getValue().forgeContent())
                .contains("Issue #12: Add App", "- App exists", "Test files changed: none")
                .doesNotContain("x\n");
    }

    private RepositoryRules rulesWithReviewAndDiff(DiffFile diff) {
        RepositoryRules.RiskRules riskRules = new RepositoryRules.RiskRules(
                List.of("**/security/**"), List.of("**/service/**"), 400, 120);
        RepositoryRules.Conventions conventions = new RepositoryRules.Conventions(
                List.of(new RepositoryRules.ForbiddenImport(
                        "sun.misc.Unsafe", "Use VarHandle instead.")));
        return new RepositoryRules(
                1, null, null,
                new RepositoryRules.Review(false, List.of(), List.of("**/*.md"), 8, 0.75),
                riskRules, conventions);
    }

    private static RepositoryContext context(RepositoryRules rules) {
        return new RepositoryContext("main", rules, "Use constructor injection.");
    }

    private static MergeRequestDetails mr(boolean draft) {
        return new MergeRequestDetails(
                "id", "7", "project", "Improve App", "MR description",
                "feature", "main", "head", "base", draft, "author",
                List.of(), "opened", "url");
    }

    private static WebhookTask task() {
        return new WebhookTask(UseCaseType.MR_REVIEW, "project", "MERGE_REQUEST", "7",
                "gitlab:project:mr:7", Map.of());
    }
}
