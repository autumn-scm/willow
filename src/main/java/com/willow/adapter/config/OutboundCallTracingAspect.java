package com.willow.adapter.config;

import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.RunStep;
import com.willow.domain.port.out.ModelPort;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.ScmPort;
import com.willow.domain.port.out.SecurityScannerPort;
import com.willow.domain.port.out.TrackerPort;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.Set;

@Aspect
@Component
public class OutboundCallTracingAspect {

    /** Local helpers on the ports; they call nothing and would only clutter the run's step list. */
    private static final Set<String> LOCAL_OPERATIONS = Set.of("isEnabled", "extractWorkItemKey");

    private final Tracer tracer;

    public OutboundCallTracingAspect(Tracer tracer) {
        this.tracer = tracer;
    }

    @Around("""
            this(com.willow.domain.port.out.ModelPort)
                    || this(com.willow.domain.port.out.ScmPort)
                    || this(com.willow.domain.port.out.TrackerPort)
                    || this(com.willow.domain.port.out.SecurityScannerPort)
            """)
    public Object traceOutboundCall(ProceedingJoinPoint joinPoint) throws Throwable {
        Object target = joinPoint.getTarget();
        boolean modelCall = target instanceof ModelPort;
        String port = modelCall ? ModelPort.class.getSimpleName()
                : target instanceof ScmPort ? ScmPort.class.getSimpleName()
                : target instanceof TrackerPort ? TrackerPort.class.getSimpleName()
                : target instanceof SecurityScannerPort ? SecurityScannerPort.class.getSimpleName()
                : target.getClass().getSimpleName();
        Span span = tracer.spanBuilder(
                        "willow." + (modelCall ? "model" : "tool") + "." + joinPoint.getSignature().getName())
                .startSpan();
        span.setAttribute("willow.port", port);
        span.setAttribute("willow.operation", joinPoint.getSignature().getName());
        span.setAttribute("willow.call.type", modelCall ? "model" : "tool");

        RunBudgetContext budget = RunBudgetContext.CURRENT.isBound() ? RunBudgetContext.CURRENT.get() : null;
        long startedAt = System.nanoTime();
        int tokensInputBefore = budget == null ? 0 : budget.tokensInput();
        int tokensOutputBefore = budget == null ? 0 : budget.tokensOutput();
        double costBefore = budget == null ? 0.0 : budget.costEur();
        String errorType = null;
        String model = null;

        try (Scope ignored = span.makeCurrent()) {
            if (RunBudgetContext.CURRENT.isBound()) {
                RunBudgetContext.CURRENT.get().assertWithinTimeBudget();
            }
            Object result = joinPoint.proceed();
            if (RunBudgetContext.CURRENT.isBound()) {
                RunBudgetContext.CURRENT.get().assertWithinTimeBudget();
            }
            span.setStatus(StatusCode.OK);
            if (result instanceof ModelResponse response) {
                model = response.modelName();
            }
            return result;
        } catch (Throwable exception) {
            errorType = exception.getClass().getSimpleName();
            span.setAttribute("error.type", exception.getClass().getName());
            span.setStatus(StatusCode.ERROR, exception instanceof BudgetExceededException
                    ? exception.getMessage()
                    : exception.getClass().getSimpleName());
            if (exception instanceof BudgetExceededException) {
                span.recordException(exception);
                span.setAttribute("willow.budget.exceeded", true);
                span.setAttribute("willow.budget.reason", exception.getMessage());
            }
            throw exception;
        } finally {
            String operation = joinPoint.getSignature().getName();
            if (budget != null && !LOCAL_OPERATIONS.contains(operation)) {
                budget.recordStep(new RunStep(
                        modelCall ? "MODEL" : "TOOL",
                        port,
                        operation,
                        errorType == null ? "OK" : "FAILED",
                        errorType,
                        model,
                        budget.tokensInput() - tokensInputBefore,
                        budget.tokensOutput() - tokensOutputBefore,
                        budget.costEur() - costBefore,
                        (System.nanoTime() - startedAt) / 1_000_000));
            }
            span.end();
        }
    }
}
