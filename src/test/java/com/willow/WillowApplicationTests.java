package com.willow;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
class WillowApplicationTests {

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void contextLoadsAndPostgres18FlywaySchemaIsApplied() {
        Integer majorVersion = jdbcClient
                .sql("SELECT current_setting('server_version_num')::int / 10000")
                .query(Integer.class)
                .single();
        assertThat(majorVersion).isGreaterThanOrEqualTo(18);

        List<String> tables = jdbcClient
                .sql("""
                        SELECT table_name
                        FROM information_schema.tables
                        WHERE table_schema = 'public'
                          AND table_type = 'BASE TABLE'
                        ORDER BY table_name
                        """)
                .query(String.class)
                .list();

        assertThat(tables).contains(
                "flyway_schema_history",
                "job_steps",
                "jobs",
                "kpi_feedback_events",
                "rules_cache",
                "webhook_events"
        );
    }

    @Test
    void postgres18NativeUuidV7WorksAsPrimaryKeyDefault() {
        UUID generated = jdbcClient
                .sql("SELECT uuidv7()")
                .query(UUID.class)
                .single();
        assertThat(generated).isNotNull();
        assertThat(generated.version()).isEqualTo(7);

        UUID eventId = jdbcClient
                .sql("""
                        INSERT INTO webhook_events (source, external_event_id, event_type, project_id, payload)
                        VALUES ('GITLAB', 'evt-m1-test-1', 'Issue Hook', '42', '{"test": true}'::jsonb)
                        RETURNING id
                        """)
                .query(UUID.class)
                .single();
        assertThat(eventId).isNotNull();
        assertThat(eventId.version()).isEqualTo(7);

        UUID jobId = jdbcClient
                .sql("""
                        INSERT INTO jobs (webhook_event_id, use_case, status, project_id, target_type, target_iid, lock_key)
                        VALUES (:eventId, 'TRIAGE', 'PENDING', '42', 'ISSUE', '1', 'gitlab:42:issue:1')
                        RETURNING id
                        """)
                .param("eventId", eventId)
                .query(UUID.class)
                .single();
        assertThat(jobId).isNotNull();
        assertThat(jobId.version()).isEqualTo(7);

        jdbcClient.sql("DELETE FROM jobs WHERE id = :id").param("id", jobId).update();
        jdbcClient.sql("DELETE FROM webhook_events WHERE id = :id").param("id", eventId).update();
    }
}
