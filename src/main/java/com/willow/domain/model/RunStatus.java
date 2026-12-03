package com.willow.domain.model;

/**
 * Outcome status for an atomic Willow use-case run recorded in {@code kpi_logs}.
 */
public enum RunStatus {
    COMPLETED,
    SKIPPED,
    FAILED,
    BUDGET_EXCEEDED
}
