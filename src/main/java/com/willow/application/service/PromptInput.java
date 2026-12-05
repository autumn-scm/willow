package com.willow.application.service;

import com.willow.domain.model.UseCaseType;

import java.util.Objects;

public record PromptInput(
        UseCaseType useCase,
        String systemInstructions,
        String source,
        String forgeContent,
        String projectId,
        String repositoryGuidelines,
        boolean expectJson,
        int maxOutputTokens,
        double temperature,
        String modelRoute
) {
    public PromptInput(
            UseCaseType useCase,
            String systemInstructions,
            String source,
            String forgeContent,
            String projectId,
            String repositoryGuidelines,
            boolean expectJson,
            int maxOutputTokens,
            double temperature
    ) {
        this(useCase, systemInstructions, source, forgeContent, projectId, repositoryGuidelines,
                expectJson, maxOutputTokens, temperature, null);
    }

    public PromptInput {
        Objects.requireNonNull(useCase, "useCase must not be null");
        Objects.requireNonNull(systemInstructions, "systemInstructions must not be null");
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("source must not be blank");
        }
        Objects.requireNonNull(forgeContent, "forgeContent must not be null");
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalArgumentException("projectId must not be blank");
        }
        repositoryGuidelines = repositoryGuidelines == null ? "" : repositoryGuidelines;
        modelRoute = modelRoute == null || modelRoute.isBlank() ? null : modelRoute.trim();
        if (maxOutputTokens < 1 || !Double.isFinite(temperature) || temperature < 0) {
            throw new IllegalArgumentException("Invalid output token limit or temperature");
        }
    }
}
