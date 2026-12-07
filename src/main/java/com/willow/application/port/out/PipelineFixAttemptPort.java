package com.willow.application.port.out;

public interface PipelineFixAttemptPort {

    long countAttempts(String projectId, String mergeRequestIid);

    boolean claimAttempt(String projectId, String mergeRequestIid, int maxAttempts);

    void initializeAttempts(String projectId, String mergeRequestIid, int attempts);
}
