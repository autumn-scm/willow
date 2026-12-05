package com.willow.application.service;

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
                deduplicationPort, dispatchPort, List.of(reviewHandler), "willow-bot");
        String reviewKey = "MR_REVIEW:project:7:head";
        when(deduplicationPort.claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.MR_REVIEW), any()))
                .thenReturn(new WebhookDeduplicationResult(true, Set.of(reviewKey)));

        service.ingest(new GitLabWebhookEvent(
                "Merge Request Hook", "delivery", "{}", "project", "developer",
                "update", null, List.of(), List.of(), false, false,
                "7", "head", "previous", null, null, null, null,
                null, null, null));

        verify(deduplicationPort).claim(eq("GITLAB:delivery"), eq("project"),
                eq(UseCaseType.MR_REVIEW), org.mockito.ArgumentMatchers.argThat(keys ->
                        keys.equals(java.util.Map.of(reviewKey, UseCaseType.MR_REVIEW))));
        verify(dispatchPort, times(1)).dispatch(any(WebhookTask.class), any());
    }
}
