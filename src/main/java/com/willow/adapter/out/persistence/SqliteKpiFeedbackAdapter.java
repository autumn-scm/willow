package com.willow.adapter.out.persistence;

import com.willow.application.port.out.KpiFeedbackPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

@Repository
public class SqliteKpiFeedbackAdapter implements KpiFeedbackPort {

    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcClient jdbcClient;

    public SqliteKpiFeedbackAdapter(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public void record(String projectId, String targetIid, String metricType, double metricValue, String detailTag) {
        jdbcClient.sql("""
                        INSERT INTO kpi_feedback_events
                            (id, project_id, target_iid, metric_type, metric_value, detail_tag)
                        VALUES
                            (:id, :projectId, :targetIid, :metricType, :metricValue, :detailTag)
                        """)
                .param("id", uuidV7())
                .param("projectId", projectId)
                .param("targetIid", targetIid)
                .param("metricType", metricType)
                .param("metricValue", metricValue)
                .param("detailTag", detailTag)
                .update();
    }

    private static String uuidV7() {
        long timestamp = Instant.now().toEpochMilli();
        long most = ((timestamp & 0xFFFFFFFFFFFFL) << 16) | 0x7000L | RANDOM.nextInt(0x1000);
        long least = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(most, least).toString();
    }
}
