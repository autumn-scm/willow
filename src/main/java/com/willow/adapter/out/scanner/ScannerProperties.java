package com.willow.adapter.out.scanner;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "willow.scanners")
public record ScannerProperties(
        String semgrepBin,
        String gitleaksBin,
        String trivyBin,
        Integer timeoutSeconds
) {
    public ScannerProperties {
        semgrepBin = normalize(semgrepBin, "semgrep");
        gitleaksBin = normalize(gitleaksBin, "gitleaks");
        trivyBin = normalize(trivyBin, "trivy");
        if (timeoutSeconds == null || timeoutSeconds < 1) {
            timeoutSeconds = 120;
        }
    }

    private static String normalize(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
