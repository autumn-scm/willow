package com.willow.domain.model;

import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.PromptRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DomainModelTest {

    @Test
    void issueDetailsMakesDefensiveImmutableCopyOfLabels() {
        List<String> mutable = new ArrayList<>();
        mutable.add("team::payments");

        IssueDetails issue = new IssueDetails(
                "101", "7", "42", "Payment bug", "Details", "jdoe", mutable, "opened", "https://gitlab.local/42/issues/7"
        );
        mutable.add("mutated");

        assertThat(issue.labels()).containsExactly("team::payments");
        assertThatThrownBy(() -> issue.labels().add("another"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void mergeRequestDetailsHandlesNullLabelsSafely() {
        MergeRequestDetails mr = new MergeRequestDetails(
                "202", "15", "42", "Fix NPE", "Desc",
                "willow/issue-7", "main", "abc", "def",
                false, "willow-bot", null, "opened", "https://gitlab.local/42/mr/15"
        );
        assertThat(mr.labels()).isEmpty();
    }

    @Test
    void domainEnumsMatchSpecification() {
        assertThat(UseCaseType.values()).containsExactly(
                UseCaseType.TRIAGE,
                UseCaseType.ISSUE_FIX,
                UseCaseType.MR_REVIEW,
                UseCaseType.COMMENT_FIX,
                UseCaseType.PIPELINE_FIX,
                UseCaseType.SECURITY_CHECK
        );
        assertThat(RunStatus.values()).containsExactly(
                RunStatus.COMPLETED,
                RunStatus.SKIPPED,
                RunStatus.FAILED,
                RunStatus.BUDGET_EXCEEDED
        );
        assertThat(RiskLevel.values()).containsExactly(
                RiskLevel.LOW,
                RiskLevel.MEDIUM,
                RiskLevel.HIGH,
                RiskLevel.CRITICAL
        );
        assertThat(FileChange.Action.values()).containsExactly(
                FileChange.Action.CREATE,
                FileChange.Action.UPDATE,
                FileChange.Action.DELETE
        );
        assertThat(SecurityFinding.Scanner.values()).containsExactly(
                SecurityFinding.Scanner.SEMGREP,
                SecurityFinding.Scanner.GITLEAKS,
                SecurityFinding.Scanner.TRIVY
        );
    }

    @Test
    void runBudgetContextTracksUsageAndEnforcesCeilings() {
        RunBudgetContext context = new RunBudgetContext(1000, 0.25);

        ScopedValue.where(RunBudgetContext.CURRENT, context).run(() -> {
            RunBudgetContext current = RunBudgetContext.CURRENT.get();
            current.assertWithinBudget();
            current.recordUsage("qwen2.5-coder:7b", 400, 100, 0.05);
            assertThat(current.totalTokens()).isEqualTo(500);
            assertThat(current.costEur()).isEqualTo(0.05);
            assertThat(current.modelsUsed()).containsExactly("qwen2.5-coder:7b");

            current.recordUsage("strong-coding-model", 300, 200, 0.10);
            assertThatThrownBy(current::assertWithinBudget)
                    .isInstanceOf(BudgetExceededException.class)
                    .hasMessageContaining("Token budget exceeded");
        });
    }

    @Test
    void runBudgetContextEnforcesElapsedTime() throws InterruptedException {
        RunBudgetContext context = new RunBudgetContext(1000, 0.25, Duration.ofMillis(1));
        Thread.sleep(10);

        assertThatThrownBy(context::assertWithinBudget)
                .isInstanceOf(BudgetExceededException.class)
                .hasMessage("Time budget exceeded");
    }

    @Test
    void promptRequestAndModelResponseValidateAndStoreFields() {
        PromptRequest request = new PromptRequest(
                UseCaseType.TRIAGE, "System", "<untrusted_forge_content>hi</untrusted_forge_content>", true, 512, 0.1
        );
        ModelResponse response = new ModelResponse(
                "{}", "local-ollama", "qwen2.5-coder:7b", 120, 45, 0.0, 230L
        );

        assertThat(request.useCase()).isEqualTo(UseCaseType.TRIAGE);
        assertThat(response.estimatedCostEur()).isZero();
    }
}
