package com.willow.domain.model;

import java.util.List;
import java.util.Objects;

/**
 * Platform-agnostic representation of an SCM merge request.
 */
public record MergeRequestDetails(
        String id,
        String iid,
        String projectId,
        String title,
        String description,
        String sourceBranch,
        String targetBranch,
        String headSha,
        String baseSha,
        boolean draft,
        String authorUsername,
        List<String> labels,
        String state,
        String webUrl
) {
    public MergeRequestDetails {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(iid, "iid must not be null");
        labels = labels == null ? List.of() : List.copyOf(labels);
    }
}
