package com.willow.adapter.out.model;

/**
 * One provider answer.
 *
 * @param outputTokens    billed output tokens, hidden reasoning included
 * @param reasoningTokens the part of {@code outputTokens} spent on hidden reasoning (0 if unknown)
 * @param finishReason    why the model stopped, normalised to lower case ("stop", "length", ...); empty if unknown
 */
record ProviderModelResponse(
        String content,
        int inputTokens,
        int outputTokens,
        int reasoningTokens,
        String finishReason,
        long latencyMs
) {
    ProviderModelResponse {
        content = content == null ? "" : content;
        finishReason = finishReason == null ? "" : finishReason;
    }

    boolean hitOutputLimit() {
        return finishReason.equals("length") || finishReason.equals("max_tokens");
    }
}
