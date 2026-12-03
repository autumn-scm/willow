package com.willow.domain.port.out;

/**
 * Hexagonal outbound port for vendor-agnostic LLM completion requests.
 */
public interface ModelPort {

    ModelResponse complete(PromptRequest request);
}
