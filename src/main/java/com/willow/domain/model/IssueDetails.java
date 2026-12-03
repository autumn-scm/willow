package com.willow.domain.model;

import java.util.List;
import java.util.Objects;

/**
 * Platform-agnostic representation of an SCM issue.
 */
public record IssueDetails(
        String id,
        String iid,
        String projectId,
        String title,
        String description,
        String authorUsername,
        List<String> labels,
        String state,
        String webUrl
) {
    public IssueDetails {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(iid, "iid must not be null");
        labels = labels == null ? List.of() : List.copyOf(labels);
    }
}
