package com.willow.domain.port.out;

/**
 * Records aggregate guardrail redaction metrics without retaining matched text.
 */
public interface GuardrailRedactionPort {

    void record(String projectId, String patternTag, int count);
}
