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
    private final long startNanos = System.nanoTime();
    private final Set<String> modelsUsed = new LinkedHashSet<>();
    private int tokensInput;
    private int tokensOutput;
    private double costEur;
    private final List<RunStep> steps = new ArrayList<>();
    private String resolvedMergeRequestIid;
    private String proposedMergeRequestIid;
    private boolean fixAttempt;
    private boolean sliceOpen;
    private String sliceLabel;
    private int sliceMaxTokens;
    private double sliceMaxCostEur;
    private int sliceStartTokens;
    private double sliceStartCostEur;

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
        if (sliceOpen) {
            int sliceTokens = totalTokens() - sliceStartTokens;
            if (sliceTokens >= sliceMaxTokens) {
                throw new BudgetExceededException("Token budget exceeded for %s: %d >= %d"
                        .formatted(sliceLabel, sliceTokens, sliceMaxTokens));
            }
            double sliceCost = costEur - sliceStartCostEur;
            if (sliceCost >= sliceMaxCostEur) {
                throw new BudgetExceededException("EUR budget exceeded for %s: %.6f >= %.6f"
                        .formatted(sliceLabel, sliceCost, sliceMaxCostEur));
            }
        }
        assertWithinTimeBudget();
    }

    /**
     * Limits what the work done until the returned slice is closed may spend, so one step of a
     * multi-step run cannot use up the allowance of the others. The run's own limits still apply.
     */
    public synchronized Slice openSlice(String label, int maxTokens, double maxCostEur) {
        if (sliceOpen) {
            throw new IllegalStateException("A budget slice is already open: " + sliceLabel);
        }
        if (maxTokens < 0 || !Double.isFinite(maxCostEur) || maxCostEur < 0.0) {
            throw new IllegalArgumentException("Slice limits must be finite and >= 0");
        }
        this.sliceOpen = true;
        this.sliceLabel = label;
        this.sliceMaxTokens = maxTokens;
        this.sliceMaxCostEur = maxCostEur;
        this.sliceStartTokens = totalTokens();
        this.sliceStartCostEur = costEur;
        return new Slice();
    }

    private synchronized void closeSlice() {
        this.sliceOpen = false;
        this.sliceLabel = null;
    }

    /** Handle for an open budget slice; close it to lift the slice limits. */
    public final class Slice implements AutoCloseable {
        private Slice() {
        }

        @Override
        public void close() {
            closeSlice();
        }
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

    public synchronized long remainingTokens() {
        long remaining = Math.max(0, maxTokensPerJob - totalTokens());
        if (sliceOpen) {
            remaining = Math.min(remaining, Math.max(0, sliceMaxTokens - (totalTokens() - sliceStartTokens)));
        }
        return remaining;
    }

    public synchronized double remainingCostEur() {
        double remaining = Math.max(0.0, maxCostEurPerJob - costEur);
        if (sliceOpen) {
            remaining = Math.min(remaining, Math.max(0.0, sliceMaxCostEur - (costEur - sliceStartCostEur)));
        }
        return remaining;
    }

    /** Tokens left in the whole run, whatever slice is open. */
    public synchronized long runRemainingTokens() {
        return Math.max(0, maxTokensPerJob - totalTokens());
    }

    /** EUR left in the whole run, whatever slice is open. */
    public synchronized double runRemainingCostEur() {
        return Math.max(0.0, maxCostEurPerJob - costEur);
    }

    public long remainingNanos() {
        return Math.max(0, deadlineNanos - System.nanoTime());
    }

    /** Wall-clock time since the run started. */
    public long elapsedMillis() {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    public long maxDurationMillis() {
        return maxDurationNanos / 1_000_000;
    }
}
