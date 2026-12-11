package com.willow.application.port.out;

public interface KpiFeedbackPort {
    void record(String projectId, String targetIid, String metricType, double metricValue, String detailTag);
}
