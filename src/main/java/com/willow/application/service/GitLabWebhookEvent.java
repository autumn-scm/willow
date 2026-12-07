package com.willow.application.service;

import java.util.List;

public record GitLabWebhookEvent(
        String eventType,
        String eventUuid,
        String rawBody,
        String projectId,
        String username,
        String action,
        String issueIid,
        List<String> labels,
        List<String> previousLabels,
        boolean labelsChangePresent,
        boolean issueContentChanged,
        String mergeRequestIid,
        String headSha,
        String oldRevision,
        String noteableType,
        String note,
        String noteId,
        String discussionId,
        String pipelineStatus,
        String pipelineId,
        String pipelineMergeRequestIid,
        String pipelineRef) {

    public GitLabWebhookEvent {
        labels = List.copyOf(labels);
        previousLabels = List.copyOf(previousLabels);
    }
}
