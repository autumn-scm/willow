package com.willow.application.usecase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.WebhookTask;
import com.willow.application.service.WebhookTaskHandler;
import com.willow.domain.model.DiffFile;
import com.willow.domain.model.DiscussionThread;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.SecurityFinding;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.port.out.SecurityScannerPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

@Service
@ConditionalOnMissingBean(name = "securityHandler")
public class SecurityCheckService implements WebhookTaskHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(SecurityCheckService.class);
    private static final List<String> DEPENDENCY_MANIFESTS = List.of(
            "pom.xml",
            "build.gradle",
            "build.gradle.kts",
            "package.json",
            "package-lock.json");
    private static final String SECURITY_EXPLAIN_ROUTE = "security-explain";
    private static final String EXPLAIN_SYSTEM_INSTRUCTIONS = """
            You are a security engineer explaining a static analysis, secret, or dependency finding.
            Return ONLY valid JSON with two string fields:
            { "riskExplanation": "...", "remediation": "..." }
            Keep both fields concise, actionable, and free of any secret values.
            """;

    private final ScmPort scmPort;
    private final SecurityScannerPort securityScannerPort;
    private final RulesLoaderService rulesLoader;
    private final PromptPipeline promptPipeline;
    private final ObjectMapper objectMapper;
    private final BotIdentity botIdentity;
    private final Path tempWorkspaceRoot;

    @Autowired
    public SecurityCheckService(
            ScmPort scmPort,
            SecurityScannerPort securityScannerPort,
            RulesLoaderService rulesLoader,
            PromptPipeline promptPipeline,
            ObjectMapper objectMapper,
            BotIdentity botIdentity,
            @Value("${willow.security.temp-workspace-root:/tmp/willow-workspaces}") String tempWorkspaceRoot) {
        this(scmPort, securityScannerPort, rulesLoader, promptPipeline, objectMapper, botIdentity,
                Path.of(tempWorkspaceRoot));
    }

    public SecurityCheckService(
            ScmPort scmPort,
            SecurityScannerPort securityScannerPort,
            RulesLoaderService rulesLoader,
            PromptPipeline promptPipeline,
            ObjectMapper objectMapper,
            BotIdentity botIdentity,
            Path tempWorkspaceRoot) {
        this.scmPort = Objects.requireNonNull(scmPort, "scmPort must not be null");
        this.securityScannerPort = Objects.requireNonNull(securityScannerPort, "securityScannerPort must not be null");
        this.rulesLoader = Objects.requireNonNull(rulesLoader, "rulesLoader must not be null");
        this.promptPipeline = Objects.requireNonNull(promptPipeline, "promptPipeline must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.botIdentity = Objects.requireNonNull(botIdentity, "botIdentity must not be null");
        this.tempWorkspaceRoot = Objects.requireNonNull(tempWorkspaceRoot, "tempWorkspaceRoot must not be null");
    }

    @Override
    public UseCaseType useCase() {
        return UseCaseType.SECURITY_CHECK;
    }

    @Override
    public RunStatus handle(WebhookTask task) {
        Objects.requireNonNull(task, "task must not be null");
        if (task.useCase() != UseCaseType.SECURITY_CHECK) {
            throw new IllegalArgumentException("SecurityCheckService cannot handle " + task.useCase());
        }

        RepositoryContext context = rulesLoader.load(task.projectId());
        RepositoryRules rules = context.rules();
        if (!rules.enabledUseCases().securityCheck()) {
            LOGGER.info("Security check skipped (disabled in repository rules): projectId={}, mr=!{}",
                    task.projectId(), task.targetIid());
            return RunStatus.SKIPPED;
        }

        MergeRequestDetails mr = scmPort.getMergeRequest(task.projectId(), task.targetIid());
        List<DiffFile> diffs = scmPort.getMergeRequestDiffs(task.projectId(), task.targetIid());

        List<SecurityFinding> findings = deduplicateFindings(scanMaterializedFiles(task.projectId(), mr, diffs));
        List<ExplainedFinding> explainedFindings = findings.stream()
                .map(finding -> new ExplainedFinding(finding, explainFinding(task.projectId(), finding)))
                .toList();

        String report = formatReport(explainedFindings);
        postOrUpdateReport(task.projectId(), task.targetIid(), report);
        LOGGER.info("Security check completed: projectId={}, mr=!{}, findings={}",
                task.projectId(), task.targetIid(), findings.size());
        return RunStatus.COMPLETED;
    }

    private List<SecurityFinding> scanMaterializedFiles(String projectId, MergeRequestDetails mr,
            List<DiffFile> diffs) {
        Path tempDir = null;
        try {
            Files.createDirectories(tempWorkspaceRoot);
            tempDir = Files.createTempDirectory(tempWorkspaceRoot, "willow-sec-");
            String ref = mr.headSha() != null && !mr.headSha().isBlank() ? mr.headSha() : mr.sourceBranch();
            Set<String> candidatePaths = collectCandidatePaths(diffs);
            int materializedCount = 0;
            for (String relativePath : candidatePaths) {
                if (materializeFile(projectId, ref, tempDir, relativePath)) {
                    materializedCount++;
                }
            }
            LOGGER.info("Materialized {} files (from {} MR diffs) at ref={} for security scan",
                    materializedCount, diffs == null ? 0 : diffs.size(), ref);
            return securityScannerPort.scanDirectory(tempDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to materialize files for security scan", e);
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static Set<String> collectCandidatePaths(List<DiffFile> diffs) {
        Set<String> paths = new LinkedHashSet<>();
        if (diffs != null) {
            for (DiffFile diff : diffs) {
                if (!diff.deletedFile() && diff.newPath() != null && !diff.newPath().isBlank()) {
                    paths.add(diff.newPath());
                }
            }
        }
        paths.addAll(DEPENDENCY_MANIFESTS);
        return paths;
    }

    private boolean materializeFile(String projectId, String ref, Path tempDir, String relativePath) throws IOException {
        Path target = tempDir.resolve(relativePath).normalize();
        if (!target.startsWith(tempDir) || target.equals(tempDir)) {
            LOGGER.warn("Skipping unsafe path during security materialization: {}", relativePath);
            return false;
        }
        Optional<String> content = scmPort.getFileContent(projectId, relativePath, ref);
        if (content.isEmpty()) {
            return false;
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(target, content.get(), StandardCharsets.UTF_8);
        return true;
    }

    private static void deleteRecursively(Path tempDir) {
        if (tempDir == null || !Files.exists(tempDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(tempDir)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException e) {
                            LOGGER.warn("Failed to delete temp security path {}: {}", path, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            LOGGER.warn("Failed to clean up temp security directory {}: {}", tempDir, e.getMessage());
        }
    }

    private String explainFinding(String projectId, SecurityFinding finding) {
        String payload = buildFindingPayload(finding);
        ModelResponse response = promptPipeline.complete(new PromptInput(
                UseCaseType.SECURITY_CHECK,
                EXPLAIN_SYSTEM_INSTRUCTIONS,
                "security_finding",
                payload,
                projectId,
                "",
                true,
                512,
                0.2,
                SECURITY_EXPLAIN_ROUTE));
        return parseExplanation(response.content());
    }

    private static List<SecurityFinding> deduplicateFindings(List<SecurityFinding> findings) {
        List<SecurityFinding> result = new ArrayList<>();
        for (SecurityFinding finding : findings) {
            int duplicateIndex = -1;
            for (int i = 0; i < result.size(); i++) {
                if (sameFinding(result.get(i), finding)) {
                    duplicateIndex = i;
                    break;
                }
            }
            if (duplicateIndex < 0) {
                result.add(finding);
            } else {
                result.set(duplicateIndex, mergeFindings(result.get(duplicateIndex), finding));
            }
        }
        return List.copyOf(result);
    }

    private static boolean sameFinding(SecurityFinding first, SecurityFinding second) {
        if (first.scanner() != second.scanner()
                || !Objects.equals(first.filePath(), second.filePath())
                || !findingFamily(first).equals(findingFamily(second))) {
            return false;
        }
        if (first.scanner() == SecurityFinding.Scanner.GITLEAKS) {
            return first.startLine() == second.startLine() && first.endLine() == second.endLine();
        }
        if (first.scanner() == SecurityFinding.Scanner.SEMGREP
                && "sql-injection".equals(findingFamily(first))) {
            return second.startLine() <= first.endLine() + 1
                    && first.startLine() <= second.endLine() + 1;
        }
        return first.startLine() == second.startLine() && first.endLine() == second.endLine();
    }

    private static String findingFamily(SecurityFinding finding) {
        if (finding.scanner() == SecurityFinding.Scanner.GITLEAKS) {
            return "secret";
        }
        if (finding.scanner() == SecurityFinding.Scanner.SEMGREP) {
            String description = (finding.ruleId() + " " + finding.message()).toLowerCase(Locale.ROOT);
            if (description.contains("sql")
                    && (description.contains("inject") || description.contains("raw query"))) {
                return "sql-injection";
            }
        }
        return finding.ruleId();
    }

    private static SecurityFinding mergeFindings(SecurityFinding first, SecurityFinding second) {
        Set<String> ruleIds = new LinkedHashSet<>(List.of(first.ruleId().split("; ")));
        ruleIds.addAll(List.of(second.ruleId().split("; ")));
        Set<String> messages = new LinkedHashSet<>();
        if (first.message() != null && !first.message().isBlank()) {
            messages.add(first.message());
        }
        if (second.message() != null && !second.message().isBlank()) {
            messages.add(second.message());
        }
        return new SecurityFinding(
                first.scanner(),
                String.join("; ", ruleIds),
                higherSeverity(first.severity(), second.severity()),
                first.filePath(),
                Math.min(first.startLine(), second.startLine()),
                Math.max(first.endLine(), second.endLine()),
                String.join(" ", messages),
                first.isSecret() || second.isSecret());
    }

    private static String higherSeverity(String first, String second) {
        return severityRank(second) > severityRank(first) ? second : first;
    }

    private static int severityRank(String severity) {
        if (severity == null) {
            return 0;
        }
        return switch (severity.toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 4;
            case "HIGH" -> 3;
            case "MEDIUM" -> 2;
            case "LOW" -> 1;
            default -> 0;
        };
    }

    private String buildFindingPayload(SecurityFinding finding) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (finding.isSecret()) {
            // Never pass secret snippets or scanner messages for secret findings to
            // ModelPort.
            payload.put("ruleId", finding.ruleId());
            payload.put("filePath", finding.filePath());
            payload.put("startLine", finding.startLine());
        } else {
            payload.put("scanner", finding.scanner().name());
            payload.put("ruleId", finding.ruleId());
            payload.put("severity", finding.severity());
            payload.put("filePath", finding.filePath());
            payload.put("startLine", finding.startLine());
            payload.put("endLine", finding.endLine());
            payload.put("message", finding.message());
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize security finding payload", e);
        }
    }

    private String parseExplanation(String content) {
        if (content == null || content.isBlank()) {
            return "Review finding and apply least-privilege / secure coding remediation.";
        }
        String trimmed = stripCodeFences(content.trim());
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            String risk = node.path("riskExplanation").asText("").trim();
            String remediation = node.path("remediation").asText("").trim();
            if (!risk.isBlank() && !remediation.isBlank()) {
                return risk + " **Remediation:** " + remediation;
            }
            if (!risk.isBlank()) {
                return risk;
            }
            if (!remediation.isBlank()) {
                return remediation;
            }
        } catch (JsonProcessingException ignored) {
            // Fall back to raw text when the model returns plain prose.
        }
        return trimmed;
    }

    private static String stripCodeFences(String text) {
        if (text.startsWith("```") && text.endsWith("```")) {
            int firstNewline = text.indexOf('\n');
            if (firstNewline > 0) {
                return text.substring(firstNewline + 1, text.length() - 3).trim();
            }
        }
        return text;
    }

    private String formatReport(List<ExplainedFinding> findings) {
        String marker = botIdentity.marker("security-report");
        StringBuilder sb = new StringBuilder();
        sb.append(marker).append("\n");
        sb.append("### ").append(botIdentity.name()).append(" Security Report\n\n");
        if (findings.isEmpty()) {
            sb.append("No security findings were detected by Gitleaks, Semgrep, or Trivy.\n");
            return sb.toString();
        }
        sb.append("| Scanner | Severity | Rule | Location | Explanation & Remediation |\n");
        sb.append("| --- | --- | --- | --- | --- |\n");
        for (ExplainedFinding entry : findings) {
            SecurityFinding finding = entry.finding();
            String location = (finding.filePath() == null ? "" : finding.filePath())
                    + ":" + finding.startLine()
                    + (finding.endLine() > finding.startLine() ? "-" + finding.endLine() : "");
            sb.append("| ")
                    .append(escapeCell(finding.scanner().name())).append(" | ")
                    .append(escapeCell(finding.severity())).append(" | ")
                    .append(escapeCell(finding.ruleId())).append(" | ")
                    .append("`").append(escapeCell(location)).append("` | ")
                    .append(escapeCell(entry.explanation())).append(" |\n");
        }
        return sb.toString();
    }

    private static String escapeCell(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("|", "\\|")
                .replace("\r", " ")
                .replace("\n", " ")
                .trim();
    }

    private void postOrUpdateReport(String projectId, String mrIid, String markdownReport) {
        String marker = botIdentity.marker("security-report");
        List<DiscussionThread> discussions = scmPort.getMergeRequestDiscussions(projectId, mrIid);
        Optional<String> existingNoteId = discussions == null
                ? Optional.empty()
                : discussions.stream()
                        .filter(thread -> thread.body() != null
                                && thread.body().contains(marker)
                                && thread.noteId() != null
                                && !thread.noteId().isBlank())
                        .map(thread -> thread.noteId())
                        .findFirst();
        if (existingNoteId.isPresent()) {
            scmPort.updateMergeRequestComment(projectId, mrIid, existingNoteId.get(), markdownReport);
        } else {
            scmPort.postMergeRequestComment(projectId, mrIid, markdownReport);
        }
    }

    private record ExplainedFinding(SecurityFinding finding, String explanation) {
    }
}
