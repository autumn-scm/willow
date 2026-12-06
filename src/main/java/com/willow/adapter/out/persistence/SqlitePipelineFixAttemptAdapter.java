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
                        SELECT COUNT(*) FROM kpi_logs
                        WHERE project_id = :projectId
                          AND target_iid = :mergeRequestIid
                          AND use_case = 'PIPELINE_FIX'
                        """)
                .param("projectId", projectId)
                .param("mergeRequestIid", mergeRequestIid)
                .query(Long.class)
                .single();
    }
}
