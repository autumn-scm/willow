package com.willow.application.port.out;

public interface PipelineFixAttemptPort {

    long countAttempts(String projectId, String mergeRequestIid);
}
