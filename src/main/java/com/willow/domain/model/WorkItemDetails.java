package com.willow.domain.model;

import java.util.Objects;

/**
 * Platform-agnostic representation of an issue-tracker work item (e.g., Jira ticket).
 */
public record WorkItemDetails(
        String key,
        String title,
        String description,
        String acceptanceCriteria,
        String status,
        String webUrl
) {
    public WorkItemDetails {
        Objects.requireNonNull(key, "key must not be null");
    }
}
