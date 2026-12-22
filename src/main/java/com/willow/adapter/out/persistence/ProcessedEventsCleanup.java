package com.willow.adapter.out.persistence;

import com.willow.domain.port.out.WebhookDeduplicationPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Daily cleanup that keeps {@code processed_events} (and so willow.db) small: keys live for seven days. */
@Component
@EnableScheduling
public class ProcessedEventsCleanup {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProcessedEventsCleanup.class);
    static final int RETENTION_DAYS = 7;

    private final WebhookDeduplicationPort deduplicationPort;

    public ProcessedEventsCleanup(WebhookDeduplicationPort deduplicationPort) {
        this.deduplicationPort = deduplicationPort;
    }

    @Scheduled(cron = "0 15 3 * * *")
    public void deleteExpiredEvents() {
        try {
            int deleted = deduplicationPort.deleteOlderThanDays(RETENTION_DAYS);
            LOGGER.info("Processed-event cleanup removed {} rows older than {} days", deleted, RETENTION_DAYS);
        } catch (RuntimeException exception) {
            LOGGER.warn("Processed-event cleanup failed", exception);
        }
    }
}
