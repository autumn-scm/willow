package com.willow.application.service;

import com.willow.domain.model.RunStatus;
import com.willow.domain.model.UseCaseType;

/**
 * Application boundary for executing a routed webhook use case.
 */
public interface WebhookTaskHandler {

    UseCaseType useCase();

    RunStatus handle(WebhookTask task);
}
