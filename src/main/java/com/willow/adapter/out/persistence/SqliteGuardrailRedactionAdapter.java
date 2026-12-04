package com.willow.adapter.out.persistence;

import com.willow.domain.port.out.GuardrailRedactionPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

@Repository
public class SqliteGuardrailRedactionAdapter implements GuardrailRedactionPort {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbcClient;

    public SqliteGuardrailRedactionAdapter(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public void record(String projectId, String patternTag, int count) {
        if (count < 1) {
            throw new IllegalArgumentException("Redaction count must be positive");
        }
        jdbcClient.sql("""
                        INSERT INTO kpi_feedback_events
                            (id, project_id, metric_type, metric_value, detail_tag)
                        VALUES
                            (:id, :projectId, 'GUARDRAIL_REDACTION', :count, :patternTag)
                        """)
                .param("id", uuidV7())
                .param("projectId", projectId)
                .param("count", count)
                .param("patternTag", patternTag)
                .update();
    }

    private static String uuidV7() {
        long timestamp = Instant.now().toEpochMilli();
        long mostSignificantBits = ((timestamp & 0xFFFFFFFFFFFFL) << 16)
                | 0x7000L
                | RANDOM.nextInt(0x1000);
        long leastSignificantBits = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(mostSignificantBits, leastSignificantBits).toString();
    }
}
