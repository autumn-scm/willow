package com.willow.domain.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.time.Duration;

/**
 * Per-run budget and usage accumulator bound via Java 25 {@link ScopedValue}.
 * Tracks input/output tokens, EUR cost, and model names across all LLM calls in an atomic run,
 * enforcing {@code maxTokensPerJob} and {@code maxCostEurPerJob} before every model call.
 */
public final class RunBudgetContext {

    public static final ScopedValue<RunBudgetContext> CURRENT = ScopedValue.newInstance();

    private final int maxTokensPerJob;
    private final double maxCostEurPerJob;
    private final long maxDurationNanos;
    private final long deadlineNanos;
    private final Set<String> modelsUsed = new LinkedHashSet<>();
    private int tokensInput;
    private int tokensOutput;
    private double costEur;
    private final List<RunStep> steps = new ArrayList<>();
    private String resolvedMergeRequestIid;
    private String proposedMergeRequestIid;
    private boolean fixAttempt;

    public RunBudgetContext(int maxTokensPerJob, double maxCostEurPerJob) {
        this(maxTokensPerJob, maxCostEurPerJob, Duration.ofMinutes(5));
    }

    public RunBudgetContext(int maxTokensPerJob, double maxCostEurPerJob, Duration maxDuration) {
        if (maxTokensPerJob < 0) {
            throw new IllegalArgumentException("maxTokensPerJob must be >= 0");
        }
        if (maxCostEurPerJob < 0.0) {
            throw new IllegalArgumentException("maxCostEurPerJob must be >= 0.0");
        }
        if (maxDuration == null || maxDuration.isNegative() || maxDuration.isZero()) {
            throw new IllegalArgumentException("maxDuration must be positive");
        }
        this.maxTokensPerJob = maxTokensPerJob;
        this.maxCostEurPerJob = maxCostEurPerJob;
        this.maxDurationNanos = maxDuration.toNanos();
        this.deadlineNanos = System.nanoTime() + maxDurationNanos;
    }

    public synchronized void assertWithinBudget() {
        if (costEur >= maxCostEurPerJob) {
            throw new BudgetExceededException(
                    "EUR budget exceeded: %.6f >= %.6f".formatted(costEur, maxCostEurPerJob));
        }
        if (totalTokens() >= maxTokensPerJob) {
            throw new BudgetExceededException(
                    "Token budget exceeded: %d >= %d".formatted(totalTokens(), maxTokensPerJob));
        }
        assertWithinTimeBudget();
    }

    public void assertWithinTimeBudget() {
        if (remainingNanos() == 0) {
            throw new BudgetExceededException("Time budget exceeded");
        }
    }

    public synchronized void recordUsage(String modelName, int inputTokens, int outputTokens, double callCostEur) {
        if (modelName != null && !modelName.isBlank()) {
            modelsUsed.add(modelName);
        }
        this.tokensInput += Math.max(0, inputTokens);
        this.tokensOutput += Math.max(0, outputTokens);
        this.costEur += Math.max(0.0, callCostEur);
    }

    public synchronized void recordStep(RunStep step) {
        steps.add(step);
    }

    public synchronized List<RunStep> steps() {
        return List.copyOf(steps);
    }

    /** For runs whose webhook did not name the merge request (branch pipelines). */
    public synchronized void resolveMergeRequest(String mergeRequestIid) {
        this.resolvedMergeRequestIid = mergeRequestIid;
    }

    public synchronized String resolvedMergeRequestIid() {
        return resolvedMergeRequestIid;
    }

    public synchronized void markFixAttempt() {
        this.fixAttempt = true;
    }

    public synchronized boolean fixAttempt() {
        return fixAttempt;
    }

    /** The merge request this run's fix was opened as, or committed to. */
    public synchronized void proposeMergeRequest(String mergeRequestIid) {
        this.fixAttempt = true;
        this.proposedMergeRequestIid = mergeRequestIid;
    }

    public synchronized String proposedMergeRequestIid() {
        return proposedMergeRequestIid;
    }

    public synchronized int tokensInput() {
        return tokensInput;
    }

    public synchronized int tokensOutput() {
        return tokensOutput;
    }

    public synchronized int totalTokens() {
        return tokensInput + tokensOutput;
    }

    public synchronized double costEur() {
        return costEur;
    }

    public synchronized Set<String> modelsUsed() {
        return Set.copyOf(modelsUsed);
    }

    public int maxTokensPerJob() {
        return maxTokensPerJob;
    }

    public double maxCostEurPerJob() {
        return maxCostEurPerJob;
    }

    public long remainingTokens() {
        return Math.max(0, maxTokensPerJob - totalTokens());
    }

    public long remainingNanos() {
        return Math.max(0, deadlineNanos - System.nanoTime());
    }

    public long maxDurationMillis() {
        return maxDurationNanos / 1_000_000;
    }
}
