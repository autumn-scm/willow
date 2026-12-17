package com.willow.application.service;

import com.willow.domain.port.out.GuardrailRedactionPort;
import com.willow.domain.service.PromptInjectionDetector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * Neutralises prompt injection in human-written forge text before it is used, and records what was found.
 * Only threat tags and counts are logged or stored, never the matched text.
 */
@Service
public class PromptInjectionGuard {

    private static final Logger LOGGER = LoggerFactory.getLogger(PromptInjectionGuard.class);
    private static final String TAG_PREFIX = "PROMPT_INJECTION_";

    private final GuardrailRedactionPort metrics;
    private final PromptInjectionDetector detector = new PromptInjectionDetector();

    public PromptInjectionGuard(GuardrailRedactionPort metrics) {
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
    }

    /** Returns the neutralised text; {@code null} is treated as empty. */
    public String neutralize(String untrustedText, String projectId) {
        if (untrustedText == null) {
            return "";
        }
        PromptInjectionDetector.Result result = detector.neutralize(untrustedText);
        if (!result.threats().isEmpty()) {
            LOGGER.warn("Guardrails neutralised suspected prompt injection: projectId={}, threats={}",
                    projectId, result.threats());
            result.threats().forEach((threat, count) ->
                    metrics.record(projectId, TAG_PREFIX + threat.name(), count));
        }
        return result.text();
    }
}
