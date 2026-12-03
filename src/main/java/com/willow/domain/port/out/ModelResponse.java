package com.willow.domain.port.out;

/**
 * Vendor-agnostic LLM completion response with token accounting and cost in EUR.
 */
public record ModelResponse(
        String content,
        String providerName,
        String modelName,
        int inputTokens,
        int outputTokens,
        double estimatedCostEur,
        long latencyMs
) {
}
