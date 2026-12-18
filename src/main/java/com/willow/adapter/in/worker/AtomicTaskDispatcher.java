package com.willow.adapter.in.worker;

import com.willow.application.service.WebhookTask;
import com.willow.application.port.out.WebhookTaskDispatchPort;
import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.ModelOutputRejectedException;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.RunStatus;
import com.willow.domain.model.RunStep;
import com.willow.domain.model.UseCaseType;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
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
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import jakarta.annotation.PreDestroy;

@Component
public class AtomicTaskDispatcher implements WebhookTaskDispatchPort {

    private static final Logger LOGGER = LoggerFactory.getLogger(AtomicTaskDispatcher.class);

    private final ExecutorService executor;
    private final JdbcClient jdbcClient;
    private final org.springframework.core.env.Environment environment;
    private final Budget defaultBudget;
    private final ConcurrentHashMap<String, LockEntry> locks = new ConcurrentHashMap<>();
    private final MeterRegistry meterRegistry;
    private final Tracer tracer;
    private final ScheduledExecutorService timeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "willow-budget-timeout");
        thread.setDaemon(true);
        return thread;
    });

    public AtomicTaskDispatcher(
            @Qualifier("willowVirtualThreadExecutor") ExecutorService executor,
            JdbcClient jdbcClient,
            org.springframework.core.env.Environment environment) {
        this(executor, jdbcClient, environment, null, OpenTelemetry.noop().getTracer("com.willow"));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AtomicTaskDispatcher(
            @Qualifier("willowVirtualThreadExecutor") ExecutorService executor,
            JdbcClient jdbcClient,
            org.springframework.core.env.Environment environment,
            MeterRegistry meterRegistry,
            Tracer tracer) {
        this.executor = executor;
        this.jdbcClient = jdbcClient;
        this.meterRegistry = meterRegistry;
        this.tracer = tracer;
        this.environment = environment;
        this.defaultBudget = new Budget(
                environment.getProperty("willow.budgets.default-max-tokens-per-job", Integer.class, 32_000),
                environment.getProperty("willow.budgets.default-max-cost-eur-per-job", Double.class, 0.25),
                environment.getProperty("willow.budgets.default-max-duration-per-job", Duration.class,
                        Duration.ofMinutes(5)));
        // Fail at startup, not on the first webhook, if any use case override is invalid.
        for (UseCaseType useCase : UseCaseType.values()) {
            budgetFor(useCase);
        }
    }

    /** Limits for one run. */
    private record Budget(int maxTokens, double maxCostEur, Duration maxDuration) {
        Budget {
            if (maxTokens < 0 || !Double.isFinite(maxCostEur) || maxCostEur < 0.0
                    || maxDuration.isNegative() || maxDuration.isZero()) {
                throw new IllegalArgumentException("Webhook run budgets must be finite and positive where applicable");
            }
        }
    }

    /**
     * The default budget, with any {@code willow.budgets.<use-case>.max-*-per-job} value replacing it.
     * For example {@code willow.budgets.issue-fix.max-tokens-per-job} gives issue fixes a larger allowance.
     */
    private Budget budgetFor(UseCaseType useCase) {
        String prefix = "willow.budgets." + useCase.name().toLowerCase(Locale.ROOT).replace('_', '-') + ".";
        return new Budget(
                environment.getProperty(prefix + "max-tokens-per-job", Integer.class, defaultBudget.maxTokens()),
                environment.getProperty(prefix + "max-cost-eur-per-job", Double.class, defaultBudget.maxCostEur()),
                environment.getProperty(prefix + "max-duration-per-job", Duration.class, defaultBudget.maxDuration()));
    }

    public AtomicTaskDispatcher(
            ExecutorService executor,
            JdbcClient jdbcClient,
            org.springframework.core.env.Environment environment,
            MeterRegistry meterRegistry) {
        this(executor, jdbcClient, environment, meterRegistry, OpenTelemetry.noop().getTracer("com.willow"));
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
        Budget limits = budgetFor(task.useCase());
        RunBudgetContext budget = new RunBudgetContext(limits.maxTokens(), limits.maxCostEur(), limits.maxDuration());
        RunStatus status = RunStatus.COMPLETED;
        String decisionSummary = "Atomic run completed";
        String budgetReason = null;
        Span span = tracer.spanBuilder("willow.task").startSpan();
        span.setAttribute("willow.use_case", task.useCase().name());
        span.setAttribute("willow.project_id", task.projectId());
        span.setAttribute("willow.target_type", task.targetType());
        span.setAttribute("willow.target_iid", task.targetIid());
        span.setAttribute("willow.budget.max_tokens", limits.maxTokens());
        span.setAttribute("willow.budget.max_cost_eur", limits.maxCostEur());
        span.setAttribute("willow.budget.max_duration_ms", limits.maxDuration().toMillis());
        LockEntry lockEntry = acquireEntry(task.lockKey());
        ReentrantLock lock = lockEntry.lock;
        boolean lockAcquired = false;
        ScheduledFuture<?> timeout = null;
        try (Scope ignored = span.makeCurrent()) {
            try {
                long waitNanos = budget.remainingNanos();
                lockAcquired = waitNanos > 0 && lock.tryLock(waitNanos, TimeUnit.NANOSECONDS);
                if (!lockAcquired) {
                    throw new BudgetExceededException("Time budget exceeded waiting for target lock");
                }
                budget.assertWithinTimeBudget();
                Thread taskThread = Thread.currentThread();
                timeout = timeoutScheduler.schedule(
                        taskThread::interrupt, budget.remainingNanos(), TimeUnit.NANOSECONDS);
                LOGGER.info("Started task: useCase={}, projectId={}, target={}:{}",
                        task.useCase(), task.projectId(), task.targetType(), task.targetIid());
                RunStatus result = ScopedValue.where(RunBudgetContext.CURRENT, budget)
                        .call(() -> {
                            RunStatus runStatus = Objects.requireNonNull(
                                    action.run(), "Webhook task returned no run status");
                            budget.assertWithinTimeBudget();
                            return runStatus;
                        });
                status = result;
                decisionSummary = status == RunStatus.COMPLETED
                        ? "Atomic run completed"
                        : "Use case returned " + status;
            } catch (BudgetExceededException exception) {
                Failure failure = handleFailure(exception, task, budget);
                status = failure.status();
                budgetReason = failure.budgetReason();
                decisionSummary = failure.decisionSummary();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                Failure failure = handleFailure(exception, task, budget);
                status = failure.status();
                budgetReason = failure.budgetReason();
                decisionSummary = failure.decisionSummary();
            } catch (RuntimeException exception) {
                Failure failure = handleFailure(exception, task, budget);
                status = failure.status();
                budgetReason = failure.budgetReason();
                decisionSummary = failure.decisionSummary();
            } catch (Error error) {
                status = RunStatus.FAILED;
                decisionSummary = "Atomic run failed";
                LOGGER.error("Webhook run terminated by an error: useCase={}, projectId={}, target={}",
                        task.useCase(), task.projectId(), task.targetIid(), error);
                throw error;
            } finally {
                if (timeout != null) {
                    timeout.cancel(false);
                }
                if (lockAcquired) {
                    lock.unlock();
                }
                releaseEntry(task.lockKey());
                // Clear any interruption so the final KPI write can complete; restore it afterwards
                // unless it was caused by our own timeout (e.g. a genuine shutdownNow()).
                boolean wasInterrupted = Thread.interrupted();
                long durationMs = Math.max(0, (System.nanoTime() - startedAt) / 1_000_000);
                span.setAttribute("willow.status", status.name());
                span.setAttribute("willow.tokens.input", budget.tokensInput());
                span.setAttribute("willow.tokens.output", budget.tokensOutput());
                span.setAttribute("willow.cost.eur", budget.costEur());
                span.setAttribute("willow.duration_ms", durationMs);
                if (budgetReason != null) {
                    span.setAttribute("willow.budget.exceeded", true);
                    span.setAttribute("willow.budget.reason", budgetReason);
                    span.setStatus(StatusCode.ERROR, budgetReason);
                } else if (status == RunStatus.FAILED) {
                    span.setStatus(StatusCode.ERROR, "Task failed");
                } else {
                    span.setStatus(StatusCode.OK);
                }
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
                } finally {
                    if (wasInterrupted && budgetReason == null) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } finally {
            span.end();
        }
    }

    private record Failure(RunStatus status, String budgetReason, String decisionSummary) {}

    private Failure handleFailure(Throwable error, WebhookTask task, RunBudgetContext budget) {
        BudgetExceededException exceeded = error instanceof BudgetExceededException be ? be : expiredBudget(budget);
        if (exceeded != null) {
            String reason = exceeded.getMessage();
            LOGGER.warn("Webhook run exceeded its budget: useCase={}, projectId={}, target={}, reason={}",
                    task.useCase(), task.projectId(), task.targetIid(), reason);
            return new Failure(RunStatus.BUDGET_EXCEEDED, reason, reason);
        }
        if (error instanceof ModelOutputRejectedException) {
            // Expected: a plan or generated change failed Willow's own checks and the reason was posted on the forge.
            String reason = error.getMessage() == null ? "" : error.getMessage();
            LOGGER.warn("Webhook run stopped, model output rejected: useCase={}, projectId={}, target={}, reason={}",
                    task.useCase(), task.projectId(), task.targetIid(), reason);
            return new Failure(RunStatus.FAILED, null, "Model output rejected: "
                    + (reason.length() > 200 ? reason.substring(0, 200) : reason));
        }
        if (error instanceof InterruptedException) {
            LOGGER.error("Webhook run interrupted: useCase={}, projectId={}, target={}",
                    task.useCase(), task.projectId(), task.targetIid(), error);
            return new Failure(RunStatus.FAILED, null, "Atomic run interrupted");
        }
        LOGGER.error("Webhook run failed: useCase={}, projectId={}, target={}",
                task.useCase(), task.projectId(), task.targetIid(), error);
        return new Failure(RunStatus.FAILED, null, "Atomic run failed");
    }

    /** Reference-counted lock so idle entries are removed and the map cannot grow without bound. */
    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int refs;
    }

    private LockEntry acquireEntry(String key) {
        return locks.compute(key, (k, entry) -> {
            LockEntry result = entry == null ? new LockEntry() : entry;
            result.refs++;
            return result;
        });
    }

    private void releaseEntry(String key) {
        locks.computeIfPresent(key, (k, entry) -> --entry.refs <= 0 ? null : entry);
    }

    private static BudgetExceededException expiredBudget(RunBudgetContext budget) {
        try {
            budget.assertWithinTimeBudget();
            return null;
        } catch (BudgetExceededException exception) {
            return exception;
        }
    }

    @PreDestroy
    void stopTimeoutScheduler() {
        timeoutScheduler.shutdownNow();
    }

    private void recordMetrics(WebhookTask task, RunStatus status, RunBudgetContext budget, long durationMs) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("willow.job.runs")
                .tag("use_case", task.useCase().name())
                .tag("status", status.name())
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

        String runId = UUID.randomUUID().toString();
        String mergeRequestIid = budget.resolvedMergeRequestIid() != null
                ? budget.resolvedMergeRequestIid()
                : task.attributes().get("mergeRequestIid");

        jdbcClient.sql("""
                        INSERT INTO kpi_logs (
                            item_type, item_iid, project_path, project_web_url,
                            proposed_merge_request_iid, fix_attempt,
                            id, project_id, use_case, target_type, target_iid, status, model_used,
                            tokens_input, tokens_output, cost_eur, duration_ms, decision_summary
                        ) VALUES (
                            :itemType, :itemIid, :projectPath, :projectWebUrl,
                            :proposedMergeRequestIid, :fixAttempt,
                            :id, :projectId, :useCase, :targetType, :targetIid, :status, :modelUsed,
                            :tokensInput, :tokensOutput, :costEur, :durationMs, :decisionSummary
                        )
                        """)
                .param("itemType", mergeRequestIid == null ? task.targetType() : "MERGE_REQUEST")
                .param("itemIid", mergeRequestIid == null ? task.targetIid() : mergeRequestIid)
                .param("projectPath", task.attributes().get("projectPath"))
                .param("projectWebUrl", task.attributes().get("projectWebUrl"))
                .param("proposedMergeRequestIid", budget.proposedMergeRequestIid())
                .param("fixAttempt", budget.fixAttempt() ? 1 : 0)
                .param("id", runId)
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

        int sequence = 0;
        for (RunStep step : budget.steps()) {
            jdbcClient.sql("""
                            INSERT INTO kpi_run_steps (
                                run_id, seq, call_type, port, operation, status, error_type, model,
                                tokens_input, tokens_output, cost_eur, duration_ms
                            ) VALUES (
                                :runId, :seq, :callType, :port, :operation, :status, :errorType, :model,
                                :tokensInput, :tokensOutput, :costEur, :durationMs
                            )
                            """)
                    .param("runId", runId)
                    .param("seq", ++sequence)
                    .param("callType", step.callType())
                    .param("port", step.port())
                    .param("operation", step.operation())
                    .param("status", step.status())
                    .param("errorType", step.errorType())
                    .param("model", step.model())
                    .param("tokensInput", step.tokensInput())
                    .param("tokensOutput", step.tokensOutput())
                    .param("costEur", step.costEur())
                    .param("durationMs", step.durationMs())
                    .update();
        }
    }

}
