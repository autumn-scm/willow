package com.willow.adapter.out.scanner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.model.SecurityFinding;
import com.willow.domain.model.SecurityFinding.Scanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CliSecurityScannerAdapterTest {

    @TempDir
    Path tempDir;

    @Test
    void runsAllScannersAndParsesFindingsWithoutExposingSecretValues() {
        List<List<String>> capturedCommands = new ArrayList<>();
        ScannerProperties properties = new ScannerProperties("semgrep-bin", "gitleaks-bin", "trivy-bin", 30);

        CliSecurityScannerAdapter adapter = new CliSecurityScannerAdapter(
                properties,
                new ObjectMapper(),
                (command, workingDir, timeout) -> {
                    assertThat(workingDir).isEqualTo(tempDir);
                    capturedCommands.add(command);
                    String bin = command.getFirst();
                    if ("gitleaks-bin".equals(bin)) {
                        return new CliSecurityScannerAdapter.CommandResult(1, """
                                [
                                  {
                                    "RuleID": "gitlab-pat",
                                    "Description": "GitLab Personal Access Token",
                                    "File": "src/Config.java",
                                    "StartLine": 14,
                                    "EndLine": 14,
                                    "Secret": "glpat-SUPERSECRETVALUE12345",
                                    "Match": "token = glpat-SUPERSECRETVALUE12345"
                                  }
                                ]
                                """, "");
                    }
                    if ("semgrep-bin".equals(bin)) {
                        return new CliSecurityScannerAdapter.CommandResult(0, """
                                {
                                  "results": [
                                    {
                                      "check_id": "java.lang.security.audit.sql-injection",
                                      "path": "src/Repo.java",
                                      "start": { "line": 42 },
                                      "end": { "line": 44 },
                                      "extra": {
                                        "severity": "ERROR",
                                        "message": "Potential SQL injection"
                                      }
                                    }
                                  ]
                                }
                                """, "");
                    }
                    return new CliSecurityScannerAdapter.CommandResult(0, """
                            {
                              "Results": [
                                {
                                  "Target": "pom.xml",
                                  "Vulnerabilities": [
                                    {
                                      "VulnerabilityID": "CVE-2024-9999",
                                      "PkgName": "org.example:demo",
                                      "InstalledVersion": "1.0.0",
                                      "FixedVersion": "1.0.2",
                                      "Severity": "HIGH",
                                      "Title": "Remote code execution"
                                    }
                                  ],
                                  "Licenses": [
                                    {
                                      "Severity": "HIGH",
                                      "Name": "GPL-3.0",
                                      "PkgName": "gpl-lib"
                                    }
                                  ]
                                }
                              ]
                            }
                            """, "");
                });

        List<SecurityFinding> findings = adapter.scanDirectory(tempDir);

        assertThat(capturedCommands).hasSize(3);
        assertThat(capturedCommands.get(0).subList(0, 7)).containsExactly(
                "gitleaks-bin", "detect", "--no-git", "--source", ".", "--report-format", "json");
        assertThat(capturedCommands.get(0).get(7)).isEqualTo("--report-path");
        assertThat(capturedCommands.get(0).get(8)).endsWith(".json");
        assertThat(capturedCommands.get(1)).containsExactly(
                "semgrep-bin", "scan", "--config", "auto", "--json", ".");
        assertThat(capturedCommands.get(2)).containsExactly(
                "trivy-bin", "fs", "--offline-scan", "--format", "json",
                "--scanners", "vuln,license", ".");

        assertThat(findings).hasSize(4);

        SecurityFinding gitleaks = findings.get(0);
        assertThat(gitleaks.scanner()).isEqualTo(Scanner.GITLEAKS);
        assertThat(gitleaks.ruleId()).isEqualTo("gitlab-pat");
        assertThat(gitleaks.isSecret()).isTrue();
        assertThat(gitleaks.filePath()).isEqualTo("src/Config.java");
        assertThat(gitleaks.startLine()).isEqualTo(14);
        assertThat(gitleaks.message()).doesNotContain("glpat-SUPERSECRETVALUE12345");

        SecurityFinding semgrep = findings.get(1);
        assertThat(semgrep.scanner()).isEqualTo(Scanner.SEMGREP);
        assertThat(semgrep.severity()).isEqualTo("HIGH");
        assertThat(semgrep.isSecret()).isFalse();
        assertThat(semgrep.message()).isEqualTo("Potential SQL injection");

        SecurityFinding trivyVuln = findings.get(2);
        assertThat(trivyVuln.scanner()).isEqualTo(Scanner.TRIVY);
        assertThat(trivyVuln.ruleId()).isEqualTo("CVE-2024-9999");
        assertThat(trivyVuln.message()).contains("org.example:demo 1.0.0 (fixed in 1.0.2)");

        SecurityFinding trivyLicense = findings.get(3);
        assertThat(trivyLicense.scanner()).isEqualTo(Scanner.TRIVY);
        assertThat(trivyLicense.ruleId()).isEqualTo("LICENSE-GPL-3.0");
    }

    @Test
    void continuesWhenOneScannerBinaryIsMissingOrFails() {
        ScannerProperties properties = new ScannerProperties("semgrep", "gitleaks", "trivy", 30);

        CliSecurityScannerAdapter adapter = new CliSecurityScannerAdapter(
                properties,
                new ObjectMapper(),
                (command, workingDir, timeout) -> {
                    if ("gitleaks".equals(command.getFirst())) {
                        throw new IOException("Cannot run program \"gitleaks\"");
                    }
                    if ("semgrep".equals(command.getFirst())) {
                        return new CliSecurityScannerAdapter.CommandResult(2, "", "semgrep error");
                    }
                    return new CliSecurityScannerAdapter.CommandResult(0, """
                            {
                              "Results": [
                                {
                                  "Target": "package.json",
                                  "Vulnerabilities": [
                                    {
                                      "VulnerabilityID": "CVE-2025-1111",
                                      "PkgName": "lodash",
                                      "InstalledVersion": "4.17.15",
                                      "Severity": "MEDIUM",
                                      "Title": "Prototype pollution"
                                    }
                                  ]
                                }
                              ]
                            }
                            """, "");
                });

        List<SecurityFinding> findings = adapter.scanDirectory(tempDir);

        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.scanner()).isEqualTo(Scanner.TRIVY);
            assertThat(finding.ruleId()).isEqualTo("CVE-2025-1111");
        });
    }

    @Test
    void doesNotTreatTrivyErrorOutputAsSuccessfulFindings() {
        CliSecurityScannerAdapter adapter = new CliSecurityScannerAdapter(
                new ScannerProperties("semgrep", "gitleaks", "trivy", 30),
                new ObjectMapper(),
                (command, workingDir, timeout) -> {
                    if ("gitleaks".equals(command.getFirst())) {
                        Path report = Path.of(command.get(command.indexOf("--report-path") + 1));
                        Files.writeString(report, "[]");
                        return new CliSecurityScannerAdapter.CommandResult(0, "", "");
                    }
                    if ("semgrep".equals(command.getFirst())) {
                        return new CliSecurityScannerAdapter.CommandResult(0, "{\"results\":[]}", "");
                    }
                    return new CliSecurityScannerAdapter.CommandResult(1, """
                            {"Results":[{"Target":"package-lock.json","Vulnerabilities":[{
                              "VulnerabilityID":"CVE-2025-9999","PkgName":"lodash",
                              "InstalledVersion":"4.17.15","Severity":"HIGH"
                            }]}]}
                            """, "remote Maven repositories returned 429 Too Many Requests");
                });

        assertThat(adapter.scanDirectory(tempDir)).isEmpty();
    }

    @Test
    void scanDirectoryWithDiagnosticsCapturesScannerFailures() {
        CliSecurityScannerAdapter adapter = new CliSecurityScannerAdapter(
                new ScannerProperties("semgrep", "gitleaks", "trivy", 30),
                new ObjectMapper(),
                (command, workingDir, timeout) -> {
                    if ("gitleaks".equals(command.getFirst())) {
                        throw new IOException("Cannot run program \"gitleaks\"");
                    }
                    if ("semgrep".equals(command.getFirst())) {
                        return new CliSecurityScannerAdapter.CommandResult(2, "", "semgrep crashed");
                    }
                    return new CliSecurityScannerAdapter.CommandResult(1, "", "trivy 429 error");
                });

        var result = adapter.scanDirectoryWithDiagnostics(tempDir);

        assertThat(result.findings()).isEmpty();
        assertThat(result.errors()).containsExactly(
                "gitleaks failed to execute: Cannot run program \"gitleaks\"",
                "Semgrep failed (exit code 2): semgrep crashed",
                "Trivy failed (exit code 1): trivy 429 error");
    }
}
