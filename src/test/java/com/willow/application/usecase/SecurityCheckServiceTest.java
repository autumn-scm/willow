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
                        null, null, null, null, null, null),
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
                        "{\"riskExplanation\":\"Exposed token\",\"remediation\":\"Revoke and use env var\"}",
                        "local", "qwen", 10, 15, 0.0, 5),
                new ModelResponse(
                        "{\"riskExplanation\":\"SQL injection risk\",\"remediation\":\"Use PreparedStatement\"}",
                        "local", "qwen", 12, 18, 0.0, 5));

        RunStatus status = service().handle(task());

        assertThat(status).isEqualTo(RunStatus.COMPLETED);

        // Temp directory must be deleted after scan
        try (Stream<Path> remaining = Files.list(tempRoot)) {
            assertThat(remaining).isEmpty();
        }

        // Verify secret snippet / message NEVER reached PromptPipeline
        ArgumentCaptor<PromptInput> promptCaptor = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline, org.mockito.Mockito.times(2)).complete(promptCaptor.capture());

        PromptInput secretPrompt = promptCaptor.getAllValues().get(0);
        assertThat(secretPrompt.modelRoute()).isEqualTo("security-explain");
        assertThat(secretPrompt.forgeContent()).contains("gitlab-pat", "src/App.java", "1");
        assertThat(secretPrompt.forgeContent()).doesNotContain("glpat-SECRET1234567890", "Secret ", "detected");

        PromptInput vulnPrompt = promptCaptor.getAllValues().get(1);
        assertThat(vulnPrompt.modelRoute()).isEqualTo("security-explain");
        assertThat(vulnPrompt.forgeContent()).contains("java.sql.injection", "Unsanitized SQL query");

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmPort).postMergeRequestComment(eq("project"), eq("7"), commentCaptor.capture());
        String comment = commentCaptor.getValue();
        assertThat(comment).contains("<!-- willow-security-report -->");
        assertThat(comment).contains("gitlab-pat", "java.sql.injection", "Revoke and use env var", "Use PreparedStatement");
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
                        "{\"riskExplanation\":\"Exposed token\",\"remediation\":\"Rotate it\"}",
                        "local", "qwen", 10, 15, 0.0, 5),
                new ModelResponse(
                        "{\"riskExplanation\":\"SQL injection\",\"remediation\":\"Use parameters\"}",
                        "local", "qwen", 12, 18, 0.0, 5));

        assertThat(service().handle(task())).isEqualTo(RunStatus.COMPLETED);

        ArgumentCaptor<PromptInput> promptCaptor = ArgumentCaptor.forClass(PromptInput.class);
        verify(promptPipeline, org.mockito.Mockito.times(2)).complete(promptCaptor.capture());
        assertThat(promptCaptor.getAllValues().get(0).forgeContent())
                .contains("gitlab-pat", "generic-api-key")
                .doesNotContain("GitLab token detected");
        assertThat(promptCaptor.getAllValues().get(1).forgeContent())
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
    void deletesTempDirEvenWhenScannerThrows() throws Exception {
        when(rulesLoader.load("project")).thenReturn(new RepositoryContext("main", RepositoryRules.defaults(), ""));
        when(scmPort.getMergeRequest("project", "7")).thenReturn(mr());
        when(scmPort.getMergeRequestDiffs("project", "7")).thenReturn(List.of());
        when(scannerPort.scanDirectory(any())).thenThrow(new IllegalStateException("scanner crashed"));

        assertThatThrownBy(() -> service().handle(task()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scanner crashed");

        try (Stream<Path> remaining = Files.list(tempRoot)) {
            assertThat(remaining).isEmpty();
        }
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
