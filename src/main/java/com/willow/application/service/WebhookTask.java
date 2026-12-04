package com.willow.application.service;

import com.willow.domain.model.UseCaseType;

import java.util.Map;

public record WebhookTask(
        UseCaseType useCase,
        String projectId,
        String targetType,
        String targetIid,
        String lockKey,
        Map<String, String> attributes) {

    public WebhookTask {
        attributes = Map.copyOf(attributes);
    }
}
