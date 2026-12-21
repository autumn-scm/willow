package com.willow.application.service;

import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.PipelineEvidence;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.port.out.ScmPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvidenceServiceTest {

    private final ScmPort scm = mock(ScmPort.class);
    private final EvidenceService service = new EvidenceService(scm, new BotIdentity("Willow"));

    @Test
    void newBlockShowsTimeCostMemoryAndWaitsForCi() {
        String description = ScopedRun.call(() -> service.withRunEvidence("Closes #4"));

        assertThat(description).startsWith("Closes #4").contains("<!-- willow-evidence -->",
                "<!-- /willow-evidence -->", "**Tests:** waiting", "**Checks:** waiting",
                "**Time:**", "**Cost:** €0.0000", "**Memory:**");
    }

    @Test
    void rewritingKeepsTheCiResultsAndReplacesTheRunPart() {
        String first = service.withRunEvidence("Closes #4");
        String withCi = first.replace("**Tests:** waiting for the CI pipeline", "**Tests:** 10 run");

        String second = service.withRunEvidence(withCi);

        assertThat(second).contains("**Tests:** 10 run");
        assertThat(second.split("<!-- willow-evidence -->", -1)).hasSize(2);
    }

    @Test
    void refreshWritesTestsAndChecksIntoTheBlockOfAWillowMergeRequest() {
        String described = service.withRunEvidence("Closes #4");
        when(scm.getMergeRequest("1", "7")).thenReturn(mr("willow/issue-4-x", described));
        when(scm.getPipelineEvidence("1", "99")).thenReturn(Optional.of(new PipelineEvidence("99", "failed",
                "https://gitlab.example/p/99", Optional.of(new PipelineEvidence.TestSummary(12, 10, 1, 1, 0)),
                List.of(new PipelineEvidence.Job("build", "success", false),
                        new PipelineEvidence.Job("test", "failed", false)))));

        service.refreshCi("1", "7", "99");

        org.mockito.ArgumentCaptor<String> updated = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(scm).updateMergeRequest(eq("1"), eq("7"), updated.capture(), any(), any());
        assertThat(updated.getValue()).contains("12 run, 10 passed, 1 failed, 1 skipped", "✅ build", "❌ test",
                "[pipeline #99 failed](https://gitlab.example/p/99)", "**Cost:**")
                .doesNotContain("waiting for the CI pipeline");
    }

    @Test
    void refreshAddsABlockToAnOlderWillowMergeRequestWithoutOne() {
        when(scm.getMergeRequest("1", "7")).thenReturn(mr("willow/issue-4-x", "Closes #4"));
        when(scm.getPipelineEvidence("1", "99")).thenReturn(Optional.of(new PipelineEvidence("99", "success",
                null, Optional.empty(), List.of())));

        service.refreshCi("1", "7", "99");

        org.mockito.ArgumentCaptor<String> updated = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(scm).updateMergeRequest(eq("1"), eq("7"), updated.capture(), any(), any());
        assertThat(updated.getValue()).startsWith("Closes #4")
                .contains("published no test report", "no jobs reported");
    }

    @Test
    void refreshLeavesOtherPeoplesMergeRequestsAlone() {
        when(scm.getMergeRequest("1", "7")).thenReturn(mr("feature/x", "Mine"));

        service.refreshCi("1", "7", "99");

        verify(scm, never()).updateMergeRequest(any(), any(), any(), any(), any());
    }

    private static MergeRequestDetails mr(String branch, String description) {
        return new MergeRequestDetails("1", "7", "1", "t", description, branch, "main", "h", "b",
                false, "u", List.of(), "opened", null);
    }

    /** Runs the action inside a run budget so the block has numbers to show. */
    private static final class ScopedRun {
        static <T> T call(java.util.function.Supplier<T> action) {
            return ScopedValue.where(RunBudgetContext.CURRENT, new RunBudgetContext(1000, 1.0))
                    .call(action::get);
        }
    }
}
