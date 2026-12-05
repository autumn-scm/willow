package com.willow.domain.port.out;

import com.willow.domain.model.UseCaseType;

import java.util.Objects;

/**
 * Vendor-agnostic LLM prompt payload. The {@code userPrompt} must already be redacted by GuardrailsService.
 */
public record PromptRequest(
        UseCaseType useCase,
        String systemPrompt,
        String userPrompt,
        boolean expectJson,
        int maxOutputTokens,
        double temperature,
        String modelRoute
) {
    public PromptRequest(
            UseCaseType useCase,
            String systemPrompt,
            String userPrompt,
            boolean expectJson,
            int maxOutputTokens,
            double temperature
    ) {
        this(useCase, systemPrompt, userPrompt, expectJson, maxOutputTokens, temperature, null);
    }

    public PromptRequest {
        Objects.requireNonNull(useCase, "useCase must not be null");
        Objects.requireNonNull(systemPrompt, "systemPrompt must not be null");
        Objects.requireNonNull(userPrompt, "userPrompt must not be null");
        modelRoute = modelRoute == null || modelRoute.isBlank() ? null : modelRoute.trim();
    }
}
