package com.willow.domain.model;

import java.util.Objects;

/**
 * Represents a security scanner finding. When {@code isSecret} is {@code true},
 * the matched secret text must never be stored or forwarded to an LLM.
 */
public record SecurityFinding(
        Scanner scanner,
        String ruleId,
        String severity,
        String filePath,
        int startLine,
        int endLine,
        String message,
        boolean isSecret
) {
    public SecurityFinding {
        Objects.requireNonNull(scanner, "scanner must not be null");
        Objects.requireNonNull(ruleId, "ruleId must not be null");
    }

    public enum Scanner {
        SEMGREP,
        GITLEAKS,
        TRIVY
    }
}
