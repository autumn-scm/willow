package com.willow.adapter.in.worker;

import com.willow.application.service.WebhookTask;
import com.willow.application.port.out.WebhookTaskDispatchPort;
import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.RunStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;

import java.util.Comparator;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

@Component
public class AtomicTaskDispatcher implements WebhookTaskDispatchPort {

    private static final Logger LOGGER = LoggerFactory.getLogger(AtomicTaskDispatcher.class);

    private final ExecutorService executor;
    private final JdbcClient jdbcClient;
    private final int maxTokensPerJob;
    private final double maxCostEurPerJob;
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final MeterRegistry meterRegistry;

    public AtomicTaskDispatcher(
            @Qualifier("willowVirtualThreadExecutor") ExecutorService executor,
            JdbcClient jdbcClient,
            org.springframework.core.env.Environment environment) {
        this(executor, jdbcClient, environment, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AtomicTaskDispatcher(
            @Qualifier("willowVirtualThreadExecutor") ExecutorService executor,
            JdbcClient jdbcClient,
            org.springframework.core.env.Environment environment,
            MeterRegistry meterRegistry) {
        this.executor = executor;
        this.jdbcClient = jdbcClient;
        this.meterRegistry = meterRegistry;
        this.maxTokensPerJob = environment.getProperty("willow.budgets.default-max-tokens-per-job", Integer.class, 32_000);
        this.maxCostEurPerJob = environment.getProperty("willow.budgets.default-max-cost-eur-per-job", Double.class, 0.25);
        if (maxTokensPerJob < 0 || !Double.isFinite(maxCostEurPerJob) || maxCostEurPerJob < 0.0) {
            throw new IllegalArgumentException("Webhook run budgets must be finite and non-negative");
        }
    }

    @Override
    public void dispatch(WebhookTask task, WebhookTaskDispatchPort.TaskExecution action) {
        try {
            executor.submit(() -> execute(task, action));
        } catch (RejectedExecutionException exception) {
            LOGGER.error("Webhook task rejected: useCase={}, projectId={}, target={}",
                    task.useCase(), task.projectId(), task.targetIid(), exception);
            throw exception;
        }
    }

    private void execute(WebhookTask task, WebhookTaskDispatchPort.TaskExecution action) {
        long startedAt = System.nanoTime();
        RunBudgetContext budget = new RunBudgetContext(maxTokensPerJob, maxCostEurPerJob);
        RunStatus status = RunStatus.COMPLETED;
        String decisionSummary = "Atomic run completed";
        ReentrantLock lock = locks.computeIfAbsent(task.lockKey(), ignored -> new ReentrantLock());
        lock.lock();
        try {
            LOGGER.info("Started task: useCase={}, projectId={}, target={}:{}",
                    task.useCase(), task.projectId(), task.targetType(), task.targetIid());
            RunStatus result = ScopedValue.where(RunBudgetContext.CURRENT, budget)
                    .call(() -> Objects.requireNonNull(action.run(), "Webhook task returned no run status"));
            status = result;
            decisionSummary = status == RunStatus.COMPLETED ? "Atomic run completed" : "Use case returned " + status;
        } catch (BudgetExceededException exception) {
            status = RunStatus.BUDGET_EXCEEDED;
            decisionSummary = "Run budget exceeded";
            LOGGER.warn("Webhook run exceeded its budget: useCase={}, projectId={}, target={}",
                    task.useCase(), task.projectId(), task.targetIid());
        } catch (RuntimeException exception) {
            status = RunStatus.FAILED;
            decisionSummary = "Atomic run failed";
            LOGGER.error("Webhook run failed: useCase={}, projectId={}, target={}",
                    task.useCase(), task.projectId(), task.targetIid(), exception);
        } catch (Error error) {
            status = RunStatus.FAILED;
            decisionSummary = "Atomic run failed";
            LOGGER.error("Webhook run terminated by an error: useCase={}, projectId={}, target={}",
                    task.useCase(), task.projectId(), task.targetIid(), error);
            throw error;
        } finally {
            lock.unlock();
            long durationMs = Math.max(0, (System.nanoTime() - startedAt) / 1_000_000);
            recordMetrics(task, status, budget, durationMs);
            if (status == RunStatus.COMPLETED || status == RunStatus.SKIPPED) {
                LOGGER.info("Finished task: useCase={}, projectId={}, target={}:{}, status={}, models={}, tokens={}/{}, costEur={}, durationMs={}",
                        task.useCase(), task.projectId(), task.targetType(), task.targetIid(), status,
                        formatModelsUsed(budget), budget.tokensInput(), budget.tokensOutput(),
                        String.format(Locale.ROOT, "%.4f", budget.costEur()), durationMs);
            }
            try {
                writeKpi(task, status, budget, durationMs, decisionSummary);
            } catch (RuntimeException exception) {
                LOGGER.error("Failed to persist webhook KPI: useCase={}, projectId={}, target={}",
                        task.useCase(), task.projectId(), task.targetIid(), exception);
            }
        }
    }

    private void recordMetrics(WebhookTask task, RunStatus status, RunBudgetContext budget, long durationMs) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("willow.job.runs")
                .tag("use_case", task.useCase().name())
                .tag("status", status.name())
                .tag("project_id", task.projectId())
                .register(meterRegistry)
                .increment();
        Counter.builder("willow.job.tokens")
                .tag("direction", "input")
                .tag("use_case", task.useCase().name())
                .register(meterRegistry)
                .increment(budget.tokensInput());
        Counter.builder("willow.job.tokens")
                .tag("direction", "output")
                .tag("use_case", task.useCase().name())
                .register(meterRegistry)
                .increment(budget.tokensOutput());
        Counter.builder("willow.job.cost.eur")
                .tag("use_case", task.useCase().name())
                .register(meterRegistry)
                .increment(budget.costEur());
        Timer.builder("willow.job.duration")
                .tag("use_case", task.useCase().name())
                .tag("status", status.name())
                .register(meterRegistry)
                .record(java.time.Duration.ofMillis(durationMs));
    }

    private static String formatModelsUsed(RunBudgetContext budget) {
        String modelsUsed = budget.modelsUsed().stream()
                .sorted(Comparator.naturalOrder())
                .collect(Collectors.joining(","));
        return modelsUsed.isEmpty() ? "NONE (deterministic)" : modelsUsed;
    }

    private void writeKpi(
            WebhookTask task,
            RunStatus status,
            RunBudgetContext budget,
            long durationMs,
            String decisionSummary) {
        String modelsUsed = formatModelsUsed(budget);

        jdbcClient.sql("""
                        INSERT INTO kpi_logs (
                            id, project_id, use_case, target_type, target_iid, status, model_used,
                            tokens_input, tokens_output, cost_eur, duration_ms, decision_summary
                        ) VALUES (
                            :id, :projectId, :useCase, :targetType, :targetIid, :status, :modelUsed,
                            :tokensInput, :tokensOutput, :costEur, :durationMs, :decisionSummary
                        )
                        """)
                .param("id", UUID.randomUUID().toString())
                .param("projectId", task.projectId())
                .param("useCase", task.useCase().name())
                .param("targetType", task.targetType())
                .param("targetIid", task.targetIid())
                .param("status", status.name())
                .param("modelUsed", modelsUsed)
                .param("tokensInput", budget.tokensInput())
                .param("tokensOutput", budget.tokensOutput())
                .param("costEur", budget.costEur())
                .param("durationMs", durationMs)
                .param("decisionSummary", decisionSummary)
                .update();
    }

}
