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
}
