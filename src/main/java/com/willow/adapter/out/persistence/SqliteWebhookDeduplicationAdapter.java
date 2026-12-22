package com.willow.adapter.out.persistence;

import com.willow.domain.model.UseCaseType;
import com.willow.domain.model.WebhookDeduplicationResult;
import com.willow.domain.port.out.WebhookDeduplicationPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

@Repository
public class SqliteWebhookDeduplicationAdapter implements WebhookDeduplicationPort {

    private final JdbcClient jdbcClient;

    public SqliteWebhookDeduplicationAdapter(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    @Transactional
    public WebhookDeduplicationResult claim(
            String deliveryKey,
            String projectId,
            UseCaseType deliveryUseCase,
            Map<String, UseCaseType> semanticKeys) {
        if (!insert(deliveryKey, deliveryUseCase, projectId)) {
            return new WebhookDeduplicationResult(false, Set.of());
        }

        Set<String> claimedSemanticKeys = new LinkedHashSet<>();
        for (Map.Entry<String, UseCaseType> semanticKey : semanticKeys.entrySet()) {
            if (insert(semanticKey.getKey(), semanticKey.getValue(), projectId)) {
                claimedSemanticKeys.add(semanticKey.getKey());
            }
        }
        return new WebhookDeduplicationResult(true, claimedSemanticKeys);
    }

    @Override
    public void release(String semanticKey) {
        jdbcClient.sql("DELETE FROM processed_events WHERE event_key = :key")
                .param("key", semanticKey)
                .update();
    }

    @Override
    public int deleteOlderThanDays(int days) {
        return jdbcClient.sql("""
                        DELETE FROM processed_events
                        WHERE processed_at < strftime('%Y-%m-%dT%H:%M:%fZ', 'now', :offset)
                        """)
                .param("offset", "-" + days + " days")
                .update();
    }

    private boolean insert(String eventKey, UseCaseType useCase, String projectId) {
        return jdbcClient.sql("""
                        INSERT OR IGNORE INTO processed_events (event_key, source, use_case, project_id)
                        VALUES (:eventKey, 'GITLAB', :useCase, :projectId)
                        """)
                .param("eventKey", eventKey)
                .param("useCase", useCase.name())
                .param("projectId", projectId)
                .update() == 1;
    }
}
