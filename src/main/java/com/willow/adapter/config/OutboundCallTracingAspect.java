package com.willow.adapter.config;

import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.port.out.ModelPort;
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

@Aspect
@Component
public class OutboundCallTracingAspect {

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

        try (Scope ignored = span.makeCurrent()) {
            if (RunBudgetContext.CURRENT.isBound()) {
                RunBudgetContext.CURRENT.get().assertWithinTimeBudget();
            }
            Object result = joinPoint.proceed();
            if (RunBudgetContext.CURRENT.isBound()) {
                RunBudgetContext.CURRENT.get().assertWithinTimeBudget();
            }
            span.setStatus(StatusCode.OK);
            return result;
        } catch (Throwable exception) {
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
            span.end();
        }
    }
}
