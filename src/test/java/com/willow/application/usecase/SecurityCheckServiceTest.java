package com.willow.application.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.rules.RepositoryContext;
import com.willow.application.rules.RepositoryRules;
import com.willow.application.service.BotIdentity;
import com.willow.application.service.PromptInput;
import com.willow.application.service.PromptPipeline;
import com.willow.application.service.RulesLoaderService;
import com.willow.application.service.WebhookTask;
import com.willow.domain.model.DiffFile;
import com.willow.domain.model.DiscussionThread;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.SecurityFinding;
import com.willow.domain.model.SecurityFinding.Scanner;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.port.out.SecurityScannerPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityCheckServiceTest {

    @TempDir
    Path tempRoot;

    private final ScmPort scmPort = mock(ScmPort.class);
    private final SecurityScannerPort scannerPort = mock(SecurityScannerPort.class);
    private final RulesLoaderService rulesLoader = mock(RulesLoaderService.class);
    private final PromptPipeline promptPipeline = mock(PromptPipeline.class);
    private final BotIdentity botIdentity = new BotIdentity("Willow");

    private SecurityCheckService service() {
        return new SecurityCheckService(
                scmPort, scannerPort, rulesLoader, promptPipeline, new ObjectMapper(), botIdentity, tempRoot);
    }

    @Test
    void skipsWhenSecurityCheckDisabledInRepositoryRules() {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext(
                "main",
                new RepositoryRules(
                        1,
                        new RepositoryRules.EnabledUseCases(true, true, true, true, true, false),
                        null, null, null, null),
                ""));

        assertThat(service().handle(task())).isEqualTo(RunStatus.SKIPPED);
        verify(scmPort, never()).getMergeRequest(any(), any());
        verify(scannerPort, never()).scanDirectory(any());
        verify(promptPipeline, never()).complete(any());
    }

    @Test
    void materializesChangedFilesAndManifestsDeletesTempDirAndNeverSendsSecretsToModel() throws Exception {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of(
                new DiffFile("src/App.java", "src/App.java", false, false, false, "@@ -1 +1 @@\n+class App {}", 1, 0),
                new DiffFile("src/Old.java", "src/Old.java", false, true, false, "@@ -1 +0,0 @@", 0, 1)));
        when(scmPort.getFileContent("project", "src/App.java", "head-sha"))
                .thenReturn(Optional.of("class App { String key = \"glpat-SECRET1234567890\"; }"));
        when(scmPort.getFileContent("project", "pom.xml", "head-sha"))
                .thenReturn(Optional.of("<project/>"));
        when(scmPort.getMergeRequestDiscussions("project", "7")).thenReturn(List.of());

        SecurityFinding secretFinding = new SecurityFinding(
                Scanner.GITLEAKS, "gitlab-pat", "CRITICAL", "src/App.java", 1, 1,
                "Secret glpat-SECRET1234567890 detected", true);
        SecurityFinding vulnFinding = new SecurityFinding(
                Scanner.SEMGREP, "java.sql.injection", "HIGH", "src/App.java", 12, 12,
                "Unsanitized SQL query", false);

        when(scannerPort.scanDirectory(any())).thenAnswer(invocation -> {
            Path scanDir = invocation.getArgument(0);
            assertThat(scanDir.getFileName().toString()).startsWith("willow-sec-");
            assertThat(Files.readString(scanDir.resolve("src/App.java")))
                    .contains("glpat-SECRET1234567890");
            assertThat(Files.readString(scanDir.resolve("pom.xml"))).isEqualTo("<project/>");
            assertThat(Files.exists(scanDir.resolve("src/Old.java"))).isFalse();
            return List.of(secretFinding, vulnFinding);
        });

        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse(
                        """
                                {"findings":[
                                  {"index":1,"explanation":"SQL injection risk. Remediation: Use PreparedStatement."}
                                ]}
                                """,
                        "local", "qwen", 22, 33, 0.0, 5));

        RunStatus status = service().handle(task());

        assertThat(status).isEqualTo(RunStatus.COMPLETED);

        // Temp directory must be deleted after scan
        try (Stream<Path> remaining = Files.list(tempRoot)) {
            assertThat(remaining).isEmpty();
        }

        // Verify secret snippet / message NEVER reached PromptPipeline
        ArgumentCaptor<PromptInput> promptCaptor = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline).complete(promptCaptor.capture());

        PromptInput batchPrompt = promptCaptor.getValue();
        assertThat(batchPrompt.modelRoute()).isEqualTo("security-explain");
        assertThat(batchPrompt.source()).isEqualTo("security_findings");
        assertThat(batchPrompt.forgeContent())
                .contains("java.sql.injection", "Unsanitized SQL query")
                .doesNotContain("gitlab-pat");
        assertThat(batchPrompt.forgeContent())
                .doesNotContain("glpat-SECRET1234567890", "Secret ", "detected");

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmPort).postMergeRequestComment(eq("project"), eq("7"), commentCaptor.capture());
        String comment = commentCaptor.getValue();
        assertThat(comment).contains("<!-- willow-security-report -->");
        assertThat(comment).contains(
                "gitlab-pat",
                "java.sql.injection",
                "A secret was detected. Revoke or rotate it, then remove it from tracked files.",
                "Use PreparedStatement");
    }

    @Test
    void updatesExistingSecurityReportCommentWhenMarkerAlreadyExistsAndSkipsLlmWhenClean() {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectory(any())).thenReturn(List.of());
        when(scmPort.getMergeRequestDiscussions("project", "7")).thenReturn(List.of(
                new DiscussionThread("disc-1", "note-99", "willow-bot",
                        "<!-- willow-security-report -->\nOld report", null, null, false)));

        RunStatus status = service().handle(task());

        assertThat(status).isEqualTo(RunStatus.COMPLETED);
        verify(promptPipeline, never()).complete(any());
        verify(scmPort, never()).postMergeRequestComment(any(), any(), any());
        verify(scmPort).updateMergeRequestComment(
                eq("project"), eq("7"), eq("note-99"),
                org.mockito.ArgumentMatchers.contains("No security findings were detected"));
    }

    @Test
    void consolidatesOverlappingScannerRulesForTheSameFinding() {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scmPort.getMergeRequestDiscussions("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectory(any())).thenReturn(List.of(
                new SecurityFinding(Scanner.GITLEAKS, "gitlab-pat", "CRITICAL",
                        "src/Controller.java", 31, 31, "GitLab token detected", true),
                new SecurityFinding(Scanner.GITLEAKS, "generic-api-key", "CRITICAL",
                        "src/Controller.java", 31, 31, "Generic API key detected", true),
                new SecurityFinding(Scanner.SEMGREP, "python.flask.security.injection.tainted-sql-string",
                        "HIGH", "src/security_test.py", 10, 10, "SQL injection via string construction", false),
                new SecurityFinding(Scanner.SEMGREP, "python.django.security.injection.tainted-sql-string",
                        "HIGH", "src/security_test.py", 10, 10, "SQL injection via tainted string", false),
                new SecurityFinding(Scanner.SEMGREP, "python.sqlalchemy.security.execute-raw-query",
                        "HIGH", "src/security_test.py", 11, 11, "Raw SQL injection", false)));
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse(
                        """
                                {"findings":[
                                  {"index":1,"explanation":"SQL injection. Remediation: Use parameters."}
                                ]}
                                """,
                        "local", "qwen", 22, 33, 0.0, 5));

        assertThat(service().handle(task())).isEqualTo(RunStatus.COMPLETED);

        ArgumentCaptor<PromptInput> promptCaptor = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline).complete(promptCaptor.capture());
        assertThat(promptCaptor.getAllValues().get(0).forgeContent())
                .contains("python.flask.security.injection.tainted-sql-string",
                        "python.django.security.injection.tainted-sql-string",
                        "python.sqlalchemy.security.execute-raw-query")
                .doesNotContain("gitlab-pat", "generic-api-key", "GitLab token detected");
        assertThat(promptCaptor.getAllValues().getFirst().forgeContent())
                .contains("python.flask.security.injection.tainted-sql-string",
                        "python.django.security.injection.tainted-sql-string",
                        "python.sqlalchemy.security.execute-raw-query");

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmPort).postMergeRequestComment(eq("project"), eq("7"), commentCaptor.capture());
        String report = commentCaptor.getValue();
        assertThat(report).contains("src/Controller.java:31", "src/security_test.py:10-11");
        assertThat(report.split("\\| SEMGREP \\|", -1)).hasSize(2);
    }

    @Test
    void acceptsSingleFindingObjectAndUsesScannerMessageForMissingBatchExplanations() {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scmPort.getMergeRequestDiscussions("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectory(any())).thenReturn(List.of(
                new SecurityFinding(Scanner.GITLEAKS, "gitlab-pat", "CRITICAL",
                        "src/Controller.java", 31, 31, "GitLab token detected", true),
                new SecurityFinding(Scanner.SEMGREP, "sql-injection", "HIGH",
                        "src/Repo.java", 42, 42, "SQL injection from untrusted query", false)));
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse(
                        """
                                {
                                  "index":1,
                                  "riskExplanation":"The query is vulnerable to SQL injection",
                                  "remediation":"Use a parameterized query"
                                }
                                """,
                        "local", "qwen", 20, 30, 0.0, 5));

        assertThat(service().handle(task())).isEqualTo(RunStatus.COMPLETED);

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmPort).postMergeRequestComment(eq("project"), eq("7"), commentCaptor.capture());
        String report = commentCaptor.getValue();
        assertThat(report)
                .contains("The query is vulnerable to SQL injection **Remediation:** Use a parameterized query")
                .contains("A secret was detected. Revoke or rotate it, then remove it from tracked files.")
                .doesNotContain("Review the finding and apply the recommended secure-coding remediation.");
        verify(promptPipeline).complete(any(PromptInput.class));
    }

    @Test
    void groupsFindingsWithSameScannerSeverityAndLocationIntoOneReportRow() {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scmPort.getMergeRequestDiscussions("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectory(any())).thenReturn(List.of(
                new SecurityFinding(Scanner.TRIVY, "CVE-2021-44228", "HIGH",
                        "pom.xml", 1, 1, "Remote code execution", false),
                new SecurityFinding(Scanner.TRIVY, "CVE-2021-45046", "HIGH",
                        "pom.xml", 1, 1, "Denial of service", false)));
        when(promptPipeline.complete(any(PromptInput.class))).thenReturn(
                new ModelResponse(
                        """
                                {"findings":[
                                  {"index":0,"explanation":"Upgrade Log4j to a fixed version to address the listed advisories."}
                                ]}
                                """,
                        "local", "qwen", 20, 30, 0.0, 5));

        assertThat(service().handle(task())).isEqualTo(RunStatus.COMPLETED);

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmPort).postMergeRequestComment(eq("project"), eq("7"), commentCaptor.capture());
        String report = commentCaptor.getValue();
        assertThat(report.lines().filter(line -> line.contains("| TRIVY |"))).hasSize(1);
        assertThat(report)
                .contains("CVE-2021-44228; CVE-2021-45046", "`pom.xml:1`",
                        "Upgrade Log4j to a fixed version to address the listed advisories.")
                .doesNotContain("Remote code execution. Upgrade Log4j. Denial of service.");

        ArgumentCaptor<PromptInput> promptCaptor = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline).complete(promptCaptor.capture());
        assertThat(promptCaptor.getValue().forgeContent())
                .contains("CVE-2021-44228; CVE-2021-45046", "Remote code execution", "Denial of service");
    }

    @Test
    void deletesTempDirEvenWhenScannerThrows() throws Exception {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectory(any())).thenThrow(new IllegalStateException("scanner crashed"));

        assertThatThrownBy(() -> service().handle(task()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scanner crashed");

        verify(scmPort).postMergeRequestComment("project", "7",
                "Willow was not able to complete the security check due to: scanner crashed");

        try (Stream<Path> remaining = Files.list(tempRoot)) {
            assertThat(remaining).isEmpty();
        }
    }

    @Test
    void postsMergeRequestFeedbackWhenSecurityExplainModelFails() {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectory(any())).thenReturn(List.of(
                new SecurityFinding(Scanner.SEMGREP, "sql-injection", "HIGH",
                        "src/Repo.java", 42, 42, "SQL injection", false)));
        when(promptPipeline.complete(any(PromptInput.class)))
                .thenThrow(new IllegalStateException("Local LLM service unavailable"));

        assertThatThrownBy(() -> service().handle(task()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Local LLM service unavailable");

        verify(scmPort).postMergeRequestComment("project", "7",
                "Willow was not able to complete the security check due to: Local LLM service unavailable");
    }

    @Test
    void reportsScannerDiagnosticsInSecurityReportWhenScannersFail() {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scmPort.getMergeRequestDiscussions("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectoryWithDiagnostics(any())).thenReturn(
                new SecurityScannerPort.ScanResult(
                        List.of(),
                        List.of("Trivy failed (exit code 1): remote error")));

        assertThat(service().handle(task())).isEqualTo(RunStatus.COMPLETED);

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmPort).postMergeRequestComment(eq("project"), eq("7"), commentCaptor.capture());
        assertThat(commentCaptor.getValue())
                .contains("one or more scanners failed to run", "Trivy failed (exit code 1): remote error")
                .doesNotContain("No security findings were detected by Gitleaks, Semgrep, or Trivy.");
    }

    private static WebhookTask task() {
        return new WebhookTask(
                UseCaseType.SECURITY_CHECK, "project", "MERGE_REQUEST", "7",
                "gitlab:project:sec:7", Map.of("headSha", "head-sha", "action", "open"));
    }

    private static MergeRequestDetails mr() {
        return new MergeRequestDetails(
                "id", "7", "project", "Add feature", "Desc",
                "feature", "main", "head-sha", "base-sha", false,
                "dev", List.of(), "opened", "https://gitlab.example/mr/7");
    }
}
