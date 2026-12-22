package com.willow.domain.port.out;

import com.willow.domain.model.UseCaseType;
import com.willow.domain.model.WebhookDeduplicationResult;

import java.util.Map;

/**
 * Claims a GitLab delivery and its semantic task keys as one atomic operation.
 */
public interface WebhookDeduplicationPort {

    WebhookDeduplicationResult claim(
            String deliveryKey,
            String projectId,
            UseCaseType deliveryUseCase,
            Map<String, UseCaseType> semanticKeys);

    /** Forgets a semantic key, so a run that failed can be triggered again (for example by re-adding a label). */
    default void release(String semanticKey) {
    }

    /** Deletes keys older than the given number of days. Returns how many were removed. */
    default int deleteOlderThanDays(int days) {
        return 0;
    }
}
