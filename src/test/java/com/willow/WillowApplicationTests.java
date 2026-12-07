package com.willow;

import com.willow.application.service.GuardrailsService;
import com.willow.application.port.out.PipelineFixAttemptPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WillowApplicationTests {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void sqliteProperties(DynamicPropertyRegistry registry) {
        Path dbFile = tempDir.resolve("willow-test.db");
        registry.add("spring.datasource.url",
                () -> "jdbc:sqlite:" + dbFile.toAbsolutePath() + "?journal_mode=WAL&busy_timeout=5000&foreign_keys=ON");
    }

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private GuardrailsService guardrailsService;

    @Autowired
    private PipelineFixAttemptPort pipelineFixAttemptPort;

    @Test
    void contextLoadsAndSqliteFlywaySchemaIsApplied() {
        String journalMode = jdbcClient
                .sql("PRAGMA journal_mode")
                .query(String.class)
                .single();
        assertThat(journalMode).isEqualToIgnoringCase("wal");

        Integer foreignKeys = jdbcClient
                .sql("PRAGMA foreign_keys")
                .query(Integer.class)
                .single();
        assertThat(foreignKeys).isEqualTo(1);

        List<String> tables = jdbcClient
                .sql("""
                        SELECT name
                        FROM sqlite_master
                        WHERE type = 'table'
                          AND name NOT LIKE 'sqlite_%'
                        ORDER BY name
                        """)
                .query(String.class)
                .list();

        assertThat(tables).contains(
                "flyway_schema_history",
                "kpi_feedback_events",
                "kpi_logs",
                "processed_events",
                "pipeline_fix_attempts"
        );
    }

    @Test
    void pipelineFixAttemptsAreAtomicallyBoundedPerMergeRequest() {
        String projectId = "pipeline-attempt-" + UUID.randomUUID();

        assertThat(pipelineFixAttemptPort.countAttempts(projectId, "3")).isZero();
        assertThat(pipelineFixAttemptPort.claimAttempt(projectId, "3", 0)).isFalse();
        assertThat(pipelineFixAttemptPort.claimAttempt(projectId, "3", 2)).isTrue();
        assertThat(pipelineFixAttemptPort.claimAttempt(projectId, "3", 2)).isTrue();
        assertThat(pipelineFixAttemptPort.claimAttempt(projectId, "3", 2)).isFalse();
        assertThat(pipelineFixAttemptPort.countAttempts(projectId, "3")).isEqualTo(2);
    }

    @Test
    void pipelineFixAttemptCountCanBeCarriedToProposalMergeRequest() {
        String projectId = "pipeline-proposal-attempt-" + UUID.randomUUID();

        pipelineFixAttemptPort.initializeAttempts(projectId, "12", 1);

        assertThat(pipelineFixAttemptPort.countAttempts(projectId, "12")).isEqualTo(1);
        assertThat(pipelineFixAttemptPort.claimAttempt(projectId, "12", 2)).isTrue();
        assertThat(pipelineFixAttemptPort.countAttempts(projectId, "12")).isEqualTo(2);
    }

    @Test
    void sqliteProcessedEventsAndKpiLogsRoundTrip() {
        jdbcClient.sql("""
                        INSERT INTO processed_events (event_key, source, use_case, project_id)
                        VALUES ('GITLAB:evt-m1-test-1', 'GITLAB', 'TRIAGE', '42')
                        """)
                .update();

        String kpiId = UUID.randomUUID().toString();
        jdbcClient.sql("""
                        INSERT INTO kpi_logs (id, project_id, use_case, target_type, target_iid, status, model_used, tokens_input, tokens_output, cost_eur, duration_ms, decision_summary)
                        VALUES (:id, '42', 'TRIAGE', 'ISSUE', '1', 'COMPLETED', 'NONE (deterministic)', 0, 0, 0.0, 12, 'Matched payments keyword rule')
                        """)
                .param("id", kpiId)
                .update();

        String storedEventKey = jdbcClient
                .sql("SELECT event_key FROM processed_events WHERE project_id = '42'")
                .query(String.class)
                .single();
        assertThat(storedEventKey).isEqualTo("GITLAB:evt-m1-test-1");

        String storedStatus = jdbcClient
                .sql("SELECT status FROM kpi_logs WHERE id = :id")
                .param("id", kpiId)
                .query(String.class)
                .single();
        assertThat(storedStatus).isEqualTo("COMPLETED");
    }

    @Test
    void guardrailRedactionsPersistOnlyPatternAndCount() {
        String projectId = "guardrail-" + UUID.randomUUID();
        String secret = "sensitive-value-that-never-persists";

        assertThat(guardrailsService.redact("password=" + secret, projectId)).doesNotContain(secret);

        Integer eventCount = jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM kpi_feedback_events
                        WHERE project_id = :projectId
                          AND metric_type = 'GUARDRAIL_REDACTION'
                        """)
                .param("projectId", projectId)
                .query(Integer.class)
                .single();
        String detailTag = jdbcClient.sql("""
                        SELECT detail_tag
                        FROM kpi_feedback_events
                        WHERE project_id = :projectId
                          AND metric_type = 'GUARDRAIL_REDACTION'
                        """)
                .param("projectId", projectId)
                .query(String.class)
                .single();
        assertThat(eventCount).isEqualTo(1);
        assertThat(detailTag).isEqualTo("GENERIC_SECRET");
    }
}
