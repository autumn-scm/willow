package com.willow.adapter.out.model;

record ProviderModelResponse(
        String content,
        int inputTokens,
        int outputTokens,
        long latencyMs
) {
}
