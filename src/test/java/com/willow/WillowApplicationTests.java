package com.willow;

import com.willow.application.service.GuardrailsService;
import com.willow.application.port.out.PipelineFixAttemptPort;
import com.willow.adapter.in.web.DashboardMetricsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

    @Autowired
    private DashboardMetricsService dashboardMetricsService;

    @Autowired
    private WebApplicationContext webApplicationContext;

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
    void dashboardSummaryAggregatesKpisAndUsesEur() {
        String projectId = "dashboard-" + UUID.randomUUID();
        jdbcClient.sql("""
                        INSERT INTO kpi_logs
                            (id, project_id, use_case, target_type, target_iid, status,
                             model_used, tokens_input, tokens_output, cost_eur, duration_ms)
                        VALUES
                            (:id, :projectId, 'TRIAGE', 'ISSUE', '1', 'COMPLETED',
                             'NONE (deterministic)', 100, 20, 0.25, 10)
                        """)
                .param("id", UUID.randomUUID().toString())
                .param("projectId", projectId)
                .update();
        jdbcClient.sql("""
                        INSERT INTO kpi_logs
                            (id, project_id, use_case, target_type, target_iid, status,
                             model_used, tokens_input, tokens_output, cost_eur, duration_ms, created_at)
                        VALUES
                            (:id, :projectId, 'MR_REVIEW', 'MERGE_REQUEST', '10', 'COMPLETED',
                             'review-model', 200, 30, 0.50, 20, strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
                            (:id2, :projectId, 'MR_REVIEW', 'MERGE_REQUEST', '9', 'FAILED',
                             'review-model', 80, 10, 0.20, 15, strftime('%Y-%m-%dT%H:%M:%fZ', 'now', '-8 days'))
                        """)
                .param("id", UUID.randomUUID().toString())
                .param("id2", UUID.randomUUID().toString())
                .param("projectId", projectId)
                .update();
        jdbcClient.sql("""
                        INSERT INTO kpi_feedback_events
                            (id, project_id, target_iid, metric_type, metric_value)
                        VALUES
                            (:id, :projectId, '1', 'COMMENT_RESOLVED', 1),
                            (:id2, :projectId, '1', 'COMMENT_DISMISSED', 1),
                            (:id3, :projectId, '1', 'GUARDRAIL_REDACTION', 3),
                            (:id4, :projectId, '10', 'COMMENT_RESOLVED', 1),
                            (:id5, :projectId, '10', 'COMMENT_DISMISSED', 1),
                            (:id6, :projectId, '10', 'MR_MERGED', 1)
                        """)
                .param("id", UUID.randomUUID().toString())
                .param("id2", UUID.randomUUID().toString())
                .param("id3", UUID.randomUUID().toString())
                .param("id4", UUID.randomUUID().toString())
                .param("id5", UUID.randomUUID().toString())
                .param("id6", UUID.randomUUID().toString())
                .param("projectId", projectId)
                .update();

        DashboardMetricsService.Summary summary = dashboardMetricsService.summary(projectId, 4);

        assertThat(summary.currency()).isEqualTo("EUR");
        assertThat(summary.projectId()).isEqualTo(projectId);
        assertThat(summary.weeklyCosts()).hasSize(4);
        assertThat(summary.weeklyCosts()).anySatisfy(week -> {
            assertThat(week.runs()).isEqualTo(2);
            assertThat(week.costEur()).isEqualTo(0.75);
            assertThat(week.tokensInput()).isEqualTo(300);
            assertThat(week.costPercent()).isEqualTo(100.0);
        });
        assertThat(summary.weeklyCosts()).anySatisfy(week -> {
            assertThat(week.runs()).isEqualTo(1);
            assertThat(week.costEur()).isEqualTo(0.20);
            assertThat(week.costPercent()).isLessThan(100.0);
        });
        assertThat(summary.projectWeekly()).hasSize(2);
        assertThat(summary.projectWeekly()).anySatisfy(row -> {
            assertThat(row.projectId()).isEqualTo(projectId);
            assertThat(row.costEur()).isEqualTo(0.75);
            assertThat(row.commentsResolved()).isEqualTo(2);
            assertThat(row.mergedMergeRequests()).isEqualTo(1);
        });
        assertThat(summary.mergeRequestWeekly()).hasSize(2);
        assertThat(summary.mergeRequestWeekly()).anySatisfy(row -> {
            assertThat(row.mergeRequestIid()).isEqualTo("10");
            assertThat(row.costEur()).isEqualTo(0.50);
            assertThat(row.commentsResolved()).isEqualTo(1);
            assertThat(row.commentsDismissed()).isEqualTo(1);
            assertThat(row.merged()).isEqualTo(1);
        });
        assertThat(summary.runsByUseCase()).contains(new DashboardMetricsService.CountRow("TRIAGE", 1));
        assertThat(summary.kpis().reviewUsefulnessPercent()).isEqualTo(50.0);
        assertThat(summary.kpis().guardrailRedactions()).isEqualTo(3);
        assertThat(summary.kpis().gitleaksLeakedSecrets()).isZero();
    }

    @Test
    void fixRateAndCostPerMergedFixCountOnlyWillowsFixMergeRequests() {
        String projectId = "fix-rate-" + UUID.randomUUID();
        assertThat(dashboardMetricsService.summary(projectId, 4).kpis().fixRatePercent()).isNull();
        assertThat(dashboardMetricsService.summary(projectId, 4).kpis().costPerMergedFixEur()).isNull();

        insertFixRun(projectId, "ISSUE_FIX", "20", 0.10);   // merged unchanged
        insertFixRun(projectId, "COMMENT_FIX", "20", 0.05); // follow-up on the same MR
        insertFixRun(projectId, "ISSUE_FIX", "21", 0.20);   // merged after a human push
        insertFixRun(projectId, "PIPELINE_FIX", "22", 0.30); // still open
        insertFixRun(projectId, "COMMENT_FIX", null, 0.15); // failed, no MR
        for (String[] event : new String[][] {
                {"20", "MR_MERGED"}, {"20", "MR_MERGED"}, {"21", "MR_HUMAN_EDITED"}, {"21", "MR_MERGED"},
                {"99", "MR_MERGED"}}) { // 99 was written by a person
            jdbcClient.sql("INSERT INTO kpi_feedback_events (id, project_id, target_iid, metric_type) "
                            + "VALUES (?, ?, ?, ?)")
                    .params(UUID.randomUUID().toString(), projectId, event[0], event[1])
                    .update();
        }

        DashboardMetricsService.Kpis kpis = dashboardMetricsService.summary(projectId, 4).kpis();

        assertThat(kpis.fixMergeRequestsOpened()).isEqualTo(3);
        assertThat(kpis.fixMergeRequestsMerged()).isEqualTo(1);
        assertThat(kpis.fixRatePercent()).isEqualTo(33.3333);
        assertThat(kpis.costPerMergedFixEur()).isEqualTo(0.8);
    }

    private void insertFixRun(String projectId, String useCase, String proposedIid, double cost) {
        jdbcClient.sql("""
                        INSERT INTO kpi_logs (id, project_id, use_case, target_type, target_iid, status,
                                              cost_eur, proposed_merge_request_iid, fix_attempt)
                        VALUES (?, ?, ?, 'ISSUE', '1', 'COMPLETED', ?, ?, 1)
                        """)
                .params(UUID.randomUUID().toString(), projectId, useCase, cost, proposedIid)
                .update();
    }

    @Test
    void dashboardRendersTrendAndProjectAndMergeRequestBreakdowns() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).build();
        mockMvc.perform(get("/dashboard").param("weeks", "4"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Weekly cost trend")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Cost and KPIs by project and week")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Cost and KPIs by merge request and week")));

        mockMvc.perform(get("/api/metrics/summary").param("weeks", "4"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"currency":"EUR","weeks":4}
                        """));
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
