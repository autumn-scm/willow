package com.willow.domain.model;

/**
 * Lifecycle states for a queued Willow job.
 */
public enum JobStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    SKIPPED,
    BUDGET_EXCEEDED
}
