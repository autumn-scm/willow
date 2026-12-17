package com.willow.domain.model;

/** One outbound model or tool call made during a run. Carries no arguments or content. */
public record RunStep(
        String callType,
        String port,
        String operation,
        String status,
        String errorType,
        String model,
        int tokensInput,
        int tokensOutput,
        double costEur,
        long durationMs) {
}
