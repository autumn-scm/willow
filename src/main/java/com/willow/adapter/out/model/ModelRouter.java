package com.willow.adapter.out.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.ModelOutputRejectedException;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelPort;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.PromptRequest;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@Component
@Primary
public class ModelRouter implements ModelPort {

    private static final Logger LOGGER = LoggerFactory.getLogger(ModelRouter.class);

    private final Map<String, ModelProviderAdapter> providers;
    private final Map<String, ModelRoutingProperties.Route> routes;
    private final Tracer tracer;
    private final Map<UseCaseType, String> useCaseRoutes = new EnumMap<>(UseCaseType.class);

    {
        useCaseRoutes.put(UseCaseType.TRIAGE, "triage");
        useCaseRoutes.put(UseCaseType.MR_REVIEW, "review-standard");
        useCaseRoutes.put(UseCaseType.ISSUE_FIX, "fixing");
        useCaseRoutes.put(UseCaseType.COMMENT_FIX, "fixing");
        useCaseRoutes.put(UseCaseType.PIPELINE_FIX, "pipeline-summary");
        useCaseRoutes.put(UseCaseType.SECURITY_CHECK, "security-explain");
    }

    @Autowired
    public ModelRouter(ModelRoutingProperties properties, ObjectMapper objectMapper, Tracer tracer) {
        this(properties, createProviders(properties, objectMapper), tracer);
    }

    public ModelRouter(ModelRoutingProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, OpenTelemetry.noop().getTracer("com.willow"));
    }

    ModelRouter(ModelRoutingProperties properties, Map<String, ModelProviderAdapter> providers) {
        this(properties, providers, OpenTelemetry.noop().getTracer("com.willow"));
    }

    ModelRouter(ModelRoutingProperties properties, Map<String, ModelProviderAdapter> providers, Tracer tracer) {
        this.routes = properties.routing();
        this.providers = Map.copyOf(providers);
        this.tracer = tracer;
        for (Map.Entry<String, ModelRoutingProperties.Route> entry : routes.entrySet()) {
            if (!this.providers.containsKey(entry.getValue().provider())) {
                throw new IllegalArgumentException("Unknown model provider '"
                        + entry.getValue().provider() + "' for route " + entry.getKey());
            }
        }
    }

    public ModelResponse route(String routeName, PromptRequest request) {
        ModelRoutingProperties.Route route = routes.get(routeName);
        if (route == null) {
            throw new IllegalStateException("No model route configured for " + routeName);
        }
        ModelProviderAdapter provider = providers.get(route.provider());
        if (provider == null) {
            throw new IllegalStateException("No model provider named '" + route.provider()
                    + "' configured for route " + routeName);
        }

        Span span = tracer.spanBuilder("willow.model.call")
                .startSpan();
        span.setAttribute("willow.use_case", request.useCase().name());
        span.setAttribute("willow.model.route", routeName);
        span.setAttribute("willow.model.provider", route.provider());
        span.setAttribute("willow.model.name", route.model());
        try (Scope ignored = span.makeCurrent()) {
            RunBudgetContext budget = RunBudgetContext.CURRENT.isBound()
                    ? RunBudgetContext.CURRENT.get()
                    : null;
            PromptRequest boundedRequest = request;
            // Hidden reasoning is drawn from the same output limit as the answer, so reasoning models get extra
            // room on top of what the answer itself may use. The run budget still caps the total.
            int allowance = route.reasoningTokenAllowance();
            if (budget != null) {
                budget.assertWithinBudget();
                int remainingOutputTokens = (int) Math.min(Integer.MAX_VALUE, budget.remainingTokens());
                boundedRequest = new PromptRequest(request.useCase(), request.systemPrompt(), request.userPrompt(),
                        request.expectJson(), Math.min(request.maxOutputTokens() + allowance, remainingOutputTokens),
                        request.temperature(), request.modelRoute());
            } else if (allowance > 0) {
                boundedRequest = new PromptRequest(request.useCase(), request.systemPrompt(), request.userPrompt(),
                        request.expectJson(), request.maxOutputTokens() + allowance,
                        request.temperature(), request.modelRoute());
            }
            LOGGER.info("Calling LLM: useCase={}, route={}, provider={}, model={}",
                    request.useCase(), routeName, route.provider(), route.model());
            ProviderModelResponse response = provider.complete(boundedRequest, route);
            double costEur = (response.inputTokens() / 1_000_000.0 * route.costEurPer1mIn())
                    + (response.outputTokens() / 1_000_000.0 * route.costEurPer1mOut());
            if (!Double.isFinite(costEur)) {
                throw new IllegalStateException("Model route produced a non-finite EUR cost: " + routeName);
            }
            span.setAttribute("gen_ai.usage.input_tokens", response.inputTokens());
            span.setAttribute("gen_ai.usage.output_tokens", response.outputTokens());
            span.setAttribute("willow.cost.eur", costEur);
            span.setAttribute("willow.model.latency_ms", response.latencyMs());
            span.setAttribute("gen_ai.response.finish_reasons", response.finishReason());
            if (budget != null) {
                budget.recordUsage(route.model(), response.inputTokens(), response.outputTokens(), costEur);
                budget.assertWithinBudget();
            }
            LOGGER.info("LLM response: route={}, tokens={}/{}, reasoningTokens={}, finishReason={}, costEur={}, "
                            + "latencyMs={}",
                    routeName, response.inputTokens(), response.outputTokens(), response.reasoningTokens(),
                    response.finishReason().isEmpty() ? "unknown" : response.finishReason(),
                    String.format(Locale.ROOT, "%.4f", costEur), response.latencyMs());
            if (response.hitOutputLimit() && boundedRequest.expectJson()) {
                // A JSON answer cut off at the limit cannot be used; say so instead of reporting "invalid JSON".
                throw new ModelOutputRejectedException("The model stopped at its output limit of "
                        + boundedRequest.maxOutputTokens() + " tokens before finishing its answer ("
                        + response.reasoningTokens() + " of " + response.outputTokens()
                        + " output tokens went to hidden reasoning). Answer more briefly. Operators: lower the "
                        + "reasoningEffort of route '" + routeName + "' or raise its output limit");
            }
            span.setStatus(StatusCode.OK);
            return new ModelResponse(
                    response.content(),
                    route.provider(),
                    route.model(),
                    response.inputTokens(),
                    response.outputTokens(),
                    costEur,
                    response.latencyMs());
        } catch (RuntimeException exception) {
            span.setAttribute("error.type", exception.getClass().getName());
            span.setStatus(StatusCode.ERROR, exception instanceof BudgetExceededException
                    ? exception.getMessage()
                    : exception.getClass().getSimpleName());
            if (exception instanceof BudgetExceededException) {
                span.setAttribute("willow.budget.exceeded", true);
                span.setAttribute("willow.budget.reason", exception.getMessage());
            }
            throw exception;
        } finally {
            span.end();
        }
    }

    @Override
    public ModelResponse complete(PromptRequest request) {
        String routeName = request.modelRoute() == null
                ? useCaseRoutes.get(request.useCase())
                : request.modelRoute();
        if (routeName == null) {
            throw new IllegalStateException("No model route mapped for use case " + request.useCase());
        }
        return route(routeName, request);
    }

    private static Map<String, ModelProviderAdapter> createProviders(
            ModelRoutingProperties properties,
            ObjectMapper objectMapper) {
        Map<String, ModelProviderAdapter> adapters = new LinkedHashMap<>();
        properties.providers().forEach((name, provider) -> {
            ModelProviderAdapter adapter = switch (provider.type().toLowerCase(Locale.ROOT)) {
                case "openai-compatible" -> new OpenAiCompatibleModelAdapter(
                        provider.baseUrl(), provider.apiKey(), objectMapper);
                case "ollama" -> new OllamaModelAdapter(provider.baseUrl(), objectMapper);
                default -> throw new IllegalArgumentException(
                        "Unsupported model provider type '" + provider.type() + "' for " + name);
            };
            adapters.put(name, adapter);
        });
        return adapters;
    }
}
