package com.willow.domain.model;

import java.util.List;
import java.util.Optional;

/**
 * What the project's CI pipeline reported for a merge request: overall status, the test report summary
 * (when the pipeline publishes one) and the status of each job.
 */
public record PipelineEvidence(
        String pipelineId,
        String status,
        String webUrl,
        Optional<TestSummary> tests,
        List<Job> jobs
) {
    public PipelineEvidence {
        tests = tests == null ? Optional.empty() : tests;
        jobs = jobs == null ? List.of() : List.copyOf(jobs);
    }

    /** Counts from the pipeline's test report. */
    public record TestSummary(int total, int success, int failed, int skipped, int errored) {
    }

    public record Job(String name, String status, boolean allowFailure) {
    }
}
