package com.willow.adapter.out.scanner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.model.SecurityFinding;
import com.willow.domain.model.SecurityFinding.Scanner;
import com.willow.domain.port.out.SecurityScannerPort;
import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.RunBudgetContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class CliSecurityScannerAdapter implements SecurityScannerPort {

    private static final Logger LOGGER = LoggerFactory.getLogger(CliSecurityScannerAdapter.class);

    private final ScannerProperties properties;
    private final ObjectMapper objectMapper;
    private final CommandExecutor commandExecutor;

    @Autowired
    public CliSecurityScannerAdapter(ScannerProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, CliSecurityScannerAdapter::runProcess);
    }

    CliSecurityScannerAdapter(ScannerProperties properties,
            ObjectMapper objectMapper,
            CommandExecutor commandExecutor) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.commandExecutor = Objects.requireNonNull(commandExecutor, "commandExecutor must not be null");
    }

    @Override
    public List<SecurityFinding> scanDirectory(Path targetDir) {
        return scanDirectoryWithDiagnostics(targetDir).findings();
    }

    @Override
    public ScanResult scanDirectoryWithDiagnostics(Path targetDir) {
        Objects.requireNonNull(targetDir, "targetDir must not be null");
        List<SecurityFinding> findings = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        findings.addAll(runGitleaks(targetDir, errors));
        findings.addAll(runSemgrep(targetDir, errors));
        findings.addAll(runTrivy(targetDir, errors));
        return new ScanResult(findings, errors);
    }

    private List<SecurityFinding> runGitleaks(Path targetDir, List<String> errors) {
        Path reportFile = null;
        try {
            reportFile = Files.createTempFile("willow-gitleaks-", ".json");
            List<String> command = List.of(
                    properties.gitleaksBin(), "detect", "--no-git", "--source", ".",
                    "--report-format", "json", "--report-path", reportFile.toAbsolutePath().toString());
            CommandResult result = executeSafely("gitleaks", command, targetDir, errors);
            if (result == null) {
                return List.of();
            }
            if (result.exitCode() != 0 && result.exitCode() != 1) {
                String diagnostic = summarizeDiagnostic(result.stderr());
                LOGGER.warn("Gitleaks exited with unexpected code {}: {}", result.exitCode(), result.stderr());
                errors.add("Gitleaks failed (exit code " + result.exitCode() + "): " + diagnostic);
                return List.of();
            }
            String json = Files.exists(reportFile) ? Files.readString(reportFile, StandardCharsets.UTF_8) : "";
            if (json.isBlank()) {
                json = result.stdout();
            }
            List<SecurityFinding> findings = parseGitleaksJson(json, errors);
            LOGGER.info("Gitleaks completed: exitCode={}, findings={}", result.exitCode(), findings.size());
            return findings;
        } catch (IOException e) {
            LOGGER.warn("Failed to read Gitleaks report: {}", e.getMessage());
            errors.add("Gitleaks failed to read report: " + summarizeDiagnostic(e.getMessage()));
            return List.of();
        } finally {
            if (reportFile != null) {
                try {
                    Files.deleteIfExists(reportFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private List<SecurityFinding> runSemgrep(Path targetDir, List<String> errors) {
        List<String> command = List.of(
                properties.semgrepBin(), "scan", "--config", "auto", "--json", ".");
        CommandResult result = executeSafely("semgrep", command, targetDir, errors);
        if (result == null) {
            return List.of();
        }
        if (result.exitCode() != 0 && result.exitCode() != 1) {
            String diagnostic = summarizeDiagnostic(result.stderr());
            LOGGER.warn("Semgrep exited with unexpected code {}: {}", result.exitCode(), result.stderr());
            errors.add("Semgrep failed (exit code " + result.exitCode() + "): " + diagnostic);
            return List.of();
        }
        List<SecurityFinding> findings = parseSemgrepJson(result.stdout(), errors);
        LOGGER.info("Semgrep completed: exitCode={}, findings={}", result.exitCode(), findings.size());
        return findings;
    }

    private List<SecurityFinding> runTrivy(Path targetDir, List<String> errors) {
        List<String> command = List.of(
                properties.trivyBin(), "fs", "--offline-scan", "--format", "json",
                "--scanners", "vuln,license", ".");
        CommandResult result = executeSafely("trivy", command, targetDir, errors);
        if (result == null) {
            return List.of();
        }
        if (result.exitCode() != 0) {
            String diagnostic = summarizeDiagnostic(result.stderr());
            LOGGER.warn("Trivy scan failed: exitCode={}, stderr={}",
                    result.exitCode(), diagnostic);
            errors.add("Trivy failed (exit code " + result.exitCode() + "): " + diagnostic);
            return List.of();
        }
        List<SecurityFinding> findings = parseTrivyJson(result.stdout(), errors);
        LOGGER.info("Trivy completed: exitCode={}, findings={}", result.exitCode(), findings.size());
        return findings;
    }

    private static String summarizeDiagnostic(String diagnostic) {
        if (diagnostic == null || diagnostic.isBlank()) {
            return "<empty>";
        }
        String trimmed = diagnostic.trim();
        return trimmed.length() <= 1000 ? trimmed : trimmed.substring(0, 1000) + "...";
    }

    private CommandResult executeSafely(
            String scannerName, List<String> command, Path targetDir, List<String> errors) {
        try {
            return commandExecutor.execute(command, targetDir, Duration.ofSeconds(properties.timeoutSeconds()));
        } catch (IOException e) {
            LOGGER.warn("Failed to execute {} scanner ({}): {}", scannerName, command.getFirst(), e.getMessage());
            errors.add(scannerName + " failed to execute: " + summarizeDiagnostic(e.getMessage()));
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (RunBudgetContext.CURRENT.isBound()
                    && RunBudgetContext.CURRENT.get().remainingNanos() == 0) {
                throw new BudgetExceededException("Time budget exceeded while running " + scannerName);
            }
            throw new IllegalStateException("Interrupted while executing " + scannerName, e);
        }
    }

    List<SecurityFinding> parseGitleaksJson(String stdout) {
        return parseGitleaksJson(stdout, new ArrayList<>());
    }

    private List<SecurityFinding> parseGitleaksJson(String stdout, List<String> errors) {
        if (stdout == null || stdout.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(stdout);
            if (!root.isArray()) {
                return List.of();
            }
            List<SecurityFinding> findings = new ArrayList<>();
            for (JsonNode item : root) {
                String ruleId = text(item, "RuleID", "gitleaks-secret");
                String filePath = text(item, "File", "");
                int startLine = Math.max(1, item.path("StartLine").asInt(1));
                int endLine = Math.max(startLine, item.path("EndLine").asInt(startLine));
                String description = text(item, "Description", "Potential secret detected");
                findings.add(new SecurityFinding(
                        Scanner.GITLEAKS, ruleId, "CRITICAL", filePath,
                        startLine, endLine, description, true));
            }
            return findings;
        } catch (IOException e) {
            LOGGER.warn("Failed to parse Gitleaks JSON output: {}", e.getMessage());
            errors.add("Gitleaks output could not be parsed: " + summarizeDiagnostic(e.getMessage()));
            return List.of();
        }
    }

    List<SecurityFinding> parseSemgrepJson(String stdout) {
        return parseSemgrepJson(stdout, new ArrayList<>());
    }

    private List<SecurityFinding> parseSemgrepJson(String stdout, List<String> errors) {
        if (stdout == null || stdout.isBlank()) {
            return List.of();
        }
        try {
            JsonNode results = objectMapper.readTree(stdout).path("results");
            if (!results.isArray()) {
                return List.of();
            }
            List<SecurityFinding> findings = new ArrayList<>();
            for (JsonNode item : results) {
                String ruleId = text(item, "check_id", "semgrep-finding");
                String filePath = text(item, "path", "");
                int startLine = Math.max(1, item.path("start").path("line").asInt(1));
                int endLine = Math.max(startLine, item.path("end").path("line").asInt(startLine));
                JsonNode extra = item.path("extra");
                String severity = normalizeSemgrepSeverity(text(extra, "severity", "MEDIUM"));
                String message = text(extra, "message", ruleId);
                findings.add(new SecurityFinding(
                        Scanner.SEMGREP, ruleId, severity, filePath,
                        startLine, endLine, message, false));
            }
            return findings;
        } catch (IOException e) {
            LOGGER.warn("Failed to parse Semgrep JSON output: {}", e.getMessage());
            errors.add("Semgrep output could not be parsed: " + summarizeDiagnostic(e.getMessage()));
            return List.of();
        }
    }

    List<SecurityFinding> parseTrivyJson(String stdout) {
        return parseTrivyJson(stdout, new ArrayList<>());
    }

    private List<SecurityFinding> parseTrivyJson(String stdout, List<String> errors) {
        if (stdout == null || stdout.isBlank()) {
            return List.of();
        }
        try {
            JsonNode results = objectMapper.readTree(stdout).path("Results");
            if (!results.isArray()) {
                return List.of();
            }
            List<SecurityFinding> findings = new ArrayList<>();
            for (JsonNode result : results) {
                String target = text(result, "Target", "");
                JsonNode vulns = result.path("Vulnerabilities");
                if (vulns.isArray()) {
                    for (JsonNode vuln : vulns) {
                        String vulnId = text(vuln, "VulnerabilityID", "trivy-vuln");
                        String severity = text(vuln, "Severity", "MEDIUM").toUpperCase(Locale.ROOT);
                        String pkg = text(vuln, "PkgName", "");
                        String installed = text(vuln, "InstalledVersion", "");
                        String fixed = text(vuln, "FixedVersion", "");
                        String title = text(vuln, "Title", "");
                        String message = formatTrivyVulnMessage(pkg, installed, fixed, title, vulnId);
                        findings.add(new SecurityFinding(
                                Scanner.TRIVY, vulnId, severity, target, 1, 1, message, false));
                    }
                }
                JsonNode licenses = result.path("Licenses");
                if (licenses.isArray()) {
                    for (JsonNode license : licenses) {
                        String name = text(license, "Name", "UNKNOWN");
                        String severity = text(license, "Severity", "MEDIUM").toUpperCase(Locale.ROOT);
                        String pkg = text(license, "PkgName", "");
                        String message = pkg.isBlank()
                                ? "License " + name
                                : "License " + name + " (" + pkg + ")";
                        findings.add(new SecurityFinding(
                                Scanner.TRIVY, "LICENSE-" + name, severity, target, 1, 1, message, false));
                    }
                }
            }
            return findings;
        } catch (IOException e) {
            LOGGER.warn("Failed to parse Trivy JSON output: {}", e.getMessage());
            errors.add("Trivy output could not be parsed: " + summarizeDiagnostic(e.getMessage()));
            return List.of();
        }
    }

    private static String formatTrivyVulnMessage(String pkg, String installed, String fixed,
            String title, String fallback) {
        StringBuilder sb = new StringBuilder();
        if (!pkg.isBlank()) {
            sb.append(pkg);
            if (!installed.isBlank()) {
                sb.append(' ').append(installed);
            }
            if (!fixed.isBlank()) {
                sb.append(" (fixed in ").append(fixed).append(')');
            }
        }
        if (!title.isBlank()) {
            if (!sb.isEmpty()) {
                sb.append(": ");
            }
            sb.append(title);
        }
        return sb.isEmpty() ? fallback : sb.toString();
    }

    private static String normalizeSemgrepSeverity(String raw) {
        return switch (raw.toUpperCase(Locale.ROOT)) {
            case "ERROR" -> "HIGH";
            case "WARNING" -> "MEDIUM";
            case "INFO" -> "LOW";
            default -> raw.toUpperCase(Locale.ROOT);
        };
    }

    private static String text(JsonNode node, String field, String fallback) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return fallback;
        }
        String str = value.asText("");
        return str.isBlank() ? fallback : str;
    }

    private static CommandResult runProcess(List<String> command, Path workingDir, Duration timeout)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
                .directory(workingDir.toFile())
                .start();
        AtomicReference<String> stdoutRef = new AtomicReference<>("");
        AtomicReference<String> stderrRef = new AtomicReference<>("");
        Thread outReader = Thread.ofVirtual().start(() -> {
            try {
                stdoutRef.set(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        });
        Thread errReader = Thread.ofVirtual().start(() -> {
            try {
                stderrRef.set(new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        });
        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            process.destroyForcibly();
            outReader.interrupt();
            errReader.interrupt();
            throw exception;
        }
        if (!finished) {
            process.destroyForcibly();
            outReader.join(1000);
            errReader.join(1000);
            return new CommandResult(-1, "", "Scanner timed out after " + timeout.toSeconds() + "s");
        }
        outReader.join(5000);
        errReader.join(5000);
        return new CommandResult(process.exitValue(), stdoutRef.get(), stderrRef.get());
    }

    @FunctionalInterface
    interface CommandExecutor {
        CommandResult execute(List<String> command, Path workingDir, Duration timeout)
                throws IOException, InterruptedException;
    }

    record CommandResult(int exitCode, String stdout, String stderr) {
    }
}
