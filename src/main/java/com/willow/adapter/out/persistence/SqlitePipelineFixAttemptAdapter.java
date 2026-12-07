package com.willow.adapter.out.persistence;

import com.willow.application.port.out.PipelineFixAttemptPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Objects;

@Repository
public class SqlitePipelineFixAttemptAdapter implements PipelineFixAttemptPort {

    private final JdbcClient jdbcClient;

    public SqlitePipelineFixAttemptAdapter(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    @Override
    public long countAttempts(String projectId, String mergeRequestIid) {
        return jdbcClient.sql("""
                        SELECT attempts FROM pipeline_fix_attempts
                        WHERE project_id = :projectId
                          AND merge_request_iid = :mergeRequestIid
                        """)
                .param("projectId", projectId)
                .param("mergeRequestIid", mergeRequestIid)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    @Override
    public boolean claimAttempt(String projectId, String mergeRequestIid, int maxAttempts) {
        if (maxAttempts < 0) {
            throw new IllegalArgumentException("maxAttempts cannot be negative");
        }
        return jdbcClient.sql("""
                        INSERT INTO pipeline_fix_attempts (project_id, merge_request_iid, attempts)
                        SELECT :projectId, :mergeRequestIid, 1
                        WHERE :maxAttempts > 0
                        ON CONFLICT (project_id, merge_request_iid) DO UPDATE
                        SET attempts = attempts + 1
                        WHERE attempts < :maxAttempts
                        """)
                .param("projectId", projectId)
                .param("mergeRequestIid", mergeRequestIid)
                .param("maxAttempts", maxAttempts)
                .update() == 1;
    }

    @Override
    public void initializeAttempts(String projectId, String mergeRequestIid, int attempts) {
        if (attempts < 0) {
            throw new IllegalArgumentException("attempts cannot be negative");
        }
        jdbcClient.sql("""
                        INSERT INTO pipeline_fix_attempts (project_id, merge_request_iid, attempts)
                        VALUES (:projectId, :mergeRequestIid, :attempts)
                        ON CONFLICT (project_id, merge_request_iid) DO NOTHING
                        """)
                .param("projectId", projectId)
                .param("mergeRequestIid", mergeRequestIid)
                .param("attempts", attempts)
                .update();
    }
}
