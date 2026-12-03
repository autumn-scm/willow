package com.willow.domain.port.out;

import com.willow.domain.model.WorkItemDetails;

import java.util.Optional;

/**
 * Hexagonal outbound port for optional issue-tracker integrations (e.g., Jira).
 */
public interface TrackerPort {

    boolean isEnabled();

    Optional<WorkItemDetails> findWorkItemByKey(String key);

    Optional<String> extractWorkItemKey(String text);

    void linkMergeRequest(String workItemKey, String mrUrl, String mrTitle);

    void transitionStatusIfConfigured(String workItemKey, String targetStatus);
}
