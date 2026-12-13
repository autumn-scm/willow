package com.willow.application.service;

import com.willow.domain.port.out.ScmPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class UseCaseFailureNotifierTest {

    private final ScmPort scmPort = mock(ScmPort.class);
    private final GuardrailsService guardrails = new GuardrailsService((projectId, tag, count) -> {});
    private final UseCaseFailureNotifier notifier = new UseCaseFailureNotifier(
            scmPort, guardrails, new BotIdentity("Willow"));

    @Test
    void redactsSecretsAndPiiAndTruncatesLongMessages() {
        String longMessage = "Model call to 10.20.30.40 failed with token glpat-aB3dE5fG7hJ9kL2mN4pQ "
                + "for user@example.com: " + "x".repeat(500);

        notifier.notifyIssueFailure("project-1", "42", "triage this issue",
                new IllegalStateException(longMessage));

        ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmPort).postIssueComment(eq("project-1"), eq("42"), bodyCaptor.capture());
        String body = bodyCaptor.getValue();
        assertThat(body)
                .startsWith("Willow was not able to triage this issue due to: ")
                .doesNotContain("10.20.30.40", "glpat-aB3dE5fG7hJ9kL2mN4pQ", "user@example.com")
                .contains("[REDACTED_INTERNAL_IP]", "[REDACTED_GITLAB_TOKEN]", "[REDACTED_EMAIL]")
                .endsWith("...");
        assertThat(body.length()).isLessThan(500);
    }

    @Test
    void commentFixFeedbackFallsBackToMergeRequestCommentWhenDiscussionReplyFails() {
        doThrow(new IllegalStateException("GitLab 404"))
                .when(scmPort).replyToDiscussion(eq("project-1"), eq("7"), eq("disc-1"), anyString());

        notifier.notifyCommentFixFailure("project-1", "7", "disc-1",
                new IllegalArgumentException("Fixing model returned invalid JSON"));

        verify(scmPort).replyToDiscussion("project-1", "7", "disc-1",
                "Willow was not able to answer due to: Fixing model returned invalid JSON");
        verify(scmPort).postMergeRequestComment("project-1", "7",
                "Willow was not able to answer due to: Fixing model returned invalid JSON");
    }

    @Test
    void swallowsScmErrorsWhenPostingFeedback() {
        doThrow(new IllegalStateException("GitLab unreachable"))
                .when(scmPort).postMergeRequestComment(anyString(), anyString(), anyString());

        notifier.notifyMergeRequestFailure("project-1", "7", "complete the merge request review",
                new RuntimeException("Ollama connection refused"));

        verify(scmPort).postMergeRequestComment("project-1", "7",
                "Willow was not able to complete the merge request review due to: Ollama connection refused");
    }
}
