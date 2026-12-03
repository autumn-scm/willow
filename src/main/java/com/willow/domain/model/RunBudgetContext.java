package com.willow.domain.model;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Per-run budget and usage accumulator bound via Java 25 {@link ScopedValue}.
 * Tracks input/output tokens, EUR cost, and model names across all LLM calls in an atomic run,
 * enforcing {@code maxTokensPerJob} and {@code maxCostEurPerJob} before every model call.
 */
public final class RunBudgetContext {

    public static final ScopedValue<RunBudgetContext> CURRENT = ScopedValue.newInstance();

    private final int maxTokensPerJob;
    private final double maxCostEurPerJob;
    private final Set<String> modelsUsed = new LinkedHashSet<>();
    private int tokensInput;
    private int tokensOutput;
    private double costEur;

    public RunBudgetContext(int maxTokensPerJob, double maxCostEurPerJob) {
        if (maxTokensPerJob < 0) {
            throw new IllegalArgumentException("maxTokensPerJob must be >= 0");
        }
        if (maxCostEurPerJob < 0.0) {
            throw new IllegalArgumentException("maxCostEurPerJob must be >= 0.0");
        }
        this.maxTokensPerJob = maxTokensPerJob;
        this.maxCostEurPerJob = maxCostEurPerJob;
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
    }

    public synchronized void recordUsage(String modelName, int inputTokens, int outputTokens, double callCostEur) {
        if (modelName != null && !modelName.isBlank()) {
            modelsUsed.add(modelName);
        }
        this.tokensInput += Math.max(0, inputTokens);
        this.tokensOutput += Math.max(0, outputTokens);
        this.costEur += Math.max(0.0, callCostEur);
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
}
