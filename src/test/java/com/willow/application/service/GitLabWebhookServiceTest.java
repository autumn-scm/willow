package com.willow.application.service;

import com.willow.application.port.out.KpiFeedbackPort;
import com.willow.application.port.out.WebhookTaskDispatchPort;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.model.WebhookDeduplicationResult;
import com.willow.domain.port.out.WebhookDeduplicationPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GitLabWebhookServiceTest {

    private final WebhookDeduplicationPort deduplicationPort = mock(WebhookDeduplicationPort.class);
    private final WebhookTaskDispatchPort dispatchPort = mock(WebhookTaskDispatchPort.class);

    @Test
    void skipsUnimplementedSecurityUseCaseAndStillDispatchesMergeRequestReview() {
        WebhookTaskHandler reviewHandler = new WebhookTaskHandler() {
            @Override
            public UseCaseType useCase() {
                return UseCaseType.MR_REVIEW;
            }

            @Override
            public RunStatus handle(WebhookTask task) {
                return RunStatus.COMPLETED;
            }
        };
        GitLabWebhookService service = new GitLabWebhookService(
                deduplicationPort, dispatchPort, List.of(reviewHandler),
                new BotIdentity("Willow"), "willow-bot");
        String reviewKey = "MR_REVIEW:project:7:head";
        when(deduplicationPort.claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.MR_REVIEW), any()))
                .thenReturn(new WebhookDeduplicationResult(true, Set.of(reviewKey)));

        service.ingest(new GitLabWebhookEvent(
                "Merge Request Hook", "delivery", "{}", "project", "developer",
                "update", null, List.of(), List.of(), false, false,
                "7", "head", "previous", null, null, null, null,
                null, null, null, null));

        verify(deduplicationPort).claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.MR_REVIEW), org.mockito.ArgumentMatchers.argThat(keys ->
                        keys.equals(java.util.Map.of(reviewKey, UseCaseType.MR_REVIEW))));
        verify(dispatchPort, times(1)).dispatch(any(WebhookTask.class), any());
    }

    @Test
    void routesMentionOfConfiguredGitLabBotUsername() {
        String gitLabBotUsername = "project_1_bot_40db68badc580ba727a15ffa3623b5dd";
        WebhookTaskHandler commentFixHandler = new WebhookTaskHandler() {
            @Override
            public UseCaseType useCase() {
                return UseCaseType.COMMENT_FIX;
            }

            @Override
            public RunStatus handle(WebhookTask task) {
                return RunStatus.COMPLETED;
            }
        };
        GitLabWebhookService service = new GitLabWebhookService(
                deduplicationPort, dispatchPort, List.of(commentFixHandler),
                new BotIdentity("Team Helper"), gitLabBotUsername);
        String semanticKey = "COMMENT_FIX:project:3:61";
        when(deduplicationPort.claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.COMMENT_FIX), any()))
                .thenReturn(new WebhookDeduplicationResult(true, Set.of(semanticKey)));

        service.ingest(noteEvent("@project_1_bot_40db68badc580ba727a15ffa3623b5dd please fix this"));

        verify(deduplicationPort).claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.COMMENT_FIX), org.mockito.ArgumentMatchers.argThat(keys ->
                        keys.equals(java.util.Map.of(semanticKey, UseCaseType.COMMENT_FIX))));
        verify(dispatchPort, times(1)).dispatch(any(WebhookTask.class), any());
    }

    @Test
    void routesMentionOfConfiguredIdentityName() {
        WebhookTaskHandler commentFixHandler = new WebhookTaskHandler() {
            @Override
            public UseCaseType useCase() {
                return UseCaseType.COMMENT_FIX;
            }

            @Override
            public RunStatus handle(WebhookTask task) {
                return RunStatus.COMPLETED;
            }
        };
        GitLabWebhookService service = new GitLabWebhookService(
                deduplicationPort, dispatchPort, List.of(commentFixHandler),
                new BotIdentity("Team Helper"), "");
        String semanticKey = "COMMENT_FIX:project:3:61";
        when(deduplicationPort.claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.COMMENT_FIX), any()))
                .thenReturn(new WebhookDeduplicationResult(true, Set.of(semanticKey)));

        service.ingest(noteEvent("@team-helper please fix this"));

        verify(deduplicationPort).claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.COMMENT_FIX), org.mockito.ArgumentMatchers.argThat(keys ->
                        keys.equals(java.util.Map.of(semanticKey, UseCaseType.COMMENT_FIX))));
        verify(dispatchPort, times(1)).dispatch(any(WebhookTask.class), any());
    }

    @Test
    void ignoresEmailAndLongerHandlesContainingConfiguredBotUsername() {
        String gitLabBotUsername = "project_1_bot_40db68badc580ba727a15ffa3623b5dd";
        WebhookTaskHandler commentFixHandler = new WebhookTaskHandler() {
            @Override
            public UseCaseType useCase() {
                return UseCaseType.COMMENT_FIX;
            }

            @Override
            public RunStatus handle(WebhookTask task) {
                return RunStatus.COMPLETED;
            }
        };
        GitLabWebhookService service = new GitLabWebhookService(
                deduplicationPort, dispatchPort, List.of(commentFixHandler),
                new BotIdentity("Willow"), gitLabBotUsername);

        service.ingest(noteEvent("contact@project_1_bot_40db68badc580ba727a15ffa3623b5dd "
                + "or @project_1_bot_40db68badc580ba727a15ffa3623b5dd_more"));

        verify(deduplicationPort, org.mockito.Mockito.never())
                .claim(any(), any(), any(), any());
        verify(dispatchPort, org.mockito.Mockito.never()).dispatch(any(), any());
    }

    @Test
    void countsOnlyOtherPeoplesPushesToWillowBranchesAsRewrites() {
        KpiFeedbackPort feedback = mock(KpiFeedbackPort.class);
        GitLabWebhookService service = new GitLabWebhookService(
                deduplicationPort, dispatchPort, List.of(), new BotIdentity("Willow"), "willow-bot", feedback);
        when(deduplicationPort.claim(any(), any(), any(), any()))
                .thenReturn(new WebhookDeduplicationResult(true, java.util.Set.of()));

        service.ingest(pushEvent("developer", "willow/issue-1", "Tweak the fix"));
        service.ingest(pushEvent("willow-bot", "willow/issue-2", "Fix parser"));
        service.ingest(pushEvent("developer", "feature/own-work", "Add feature"));
        service.ingest(pushEvent("developer", "willow/issue-3",
                "Merge branch 'willow/comment-fix-3' into 'willow/issue-3'"));

        verify(feedback).record("project", "7", "MR_HUMAN_EDITED", 1.0, null);
        org.mockito.Mockito.verifyNoMoreInteractions(feedback);
    }

    private static GitLabWebhookEvent pushEvent(String username, String sourceBranch, String commitMessage) {
        return new GitLabWebhookEvent(
                "Merge Request Hook", "delivery", "{}", "project", username,
                "update", null, List.of(), List.of(), false, false,
                "7", "head", "previous", null, null, null, null,
                null, null, null, null, null, null, sourceBranch, commitMessage);
    }

    private static GitLabWebhookEvent noteEvent(String note) {
        return new GitLabWebhookEvent(
                "Note Hook", "delivery", "{}", "project", "developer",
                "create", null, List.of(), List.of(), false, false,
                "3", null, null, "MergeRequest", note, "61", "discussion",
                null, null, null, null);
    }
}
