package com.willow.adapter.out.model;

import com.willow.domain.model.UseCaseType;
import com.willow.domain.port.out.ModelPort;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.PromptRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
@Primary
public class ModelRouter implements ModelPort {

    private final Map<String, ModelPort> providers = new LinkedHashMap<>();
    private final Map<String, String> routeProviders = new LinkedHashMap<>();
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
    public ModelRouter(
            @Qualifier("openAiCompatibleModelAdapter") OpenAiCompatibleModelAdapter openAiAdapter,
            @Qualifier("ollamaModelAdapter") OllamaModelAdapter ollamaAdapter,
            @Value("${willow.models.routing.triage.provider:local-ollama}") String triageProvider,
            @Value("${willow.models.routing.summary.provider:local-ollama}") String summaryProvider,
            @Value("${willow.models.routing.pipeline-summary.provider:local-ollama}") String pipelineProvider,
            @Value("${willow.models.routing.security-explain.provider:local-ollama}") String securityProvider,
            @Value("${willow.models.routing.review-standard.provider:corporate-gateway}") String reviewProvider,
            @Value("${willow.models.routing.fixing.provider:corporate-gateway}") String fixingProvider) {
        providers.put("local-ollama", ollamaAdapter);
        providers.put("ollama", ollamaAdapter);
        providers.put("corporate-gateway", openAiAdapter);
        providers.put("openai-compatible", openAiAdapter);
        routeProviders.put("triage", triageProvider);
        routeProviders.put("summary", summaryProvider);
        routeProviders.put("pipeline-summary", pipelineProvider);
        routeProviders.put("security-explain", securityProvider);
        routeProviders.put("review-standard", reviewProvider);
        routeProviders.put("fixing", fixingProvider);
    }

    public ModelRouter(Map<String, ModelPort> providers) {
        this.providers.putAll(providers);
    }

    public ModelRouter() {
    }

    public void registerProvider(String name, ModelPort provider) {
        providers.put(name, provider);
    }

    public void registerRoute(String routeName, String providerName) {
        routeProviders.put(routeName, providerName);
    }

    public String routeProviderName(String routeName) {
        return routeProviders.get(routeName);
    }

    public ModelResponse route(String routeName, PromptRequest request) {
        String providerName = routeProviders.get(routeName);
        if (providerName == null) {
            throw new IllegalStateException("No model route configured for " + routeName);
        }
        ModelPort provider = providers.get(providerName);
        if (provider == null) {
            throw new IllegalStateException("No model provider named '" + providerName
                    + "' configured for route " + routeName);
        }
        return provider.complete(request);
    }

    @Override
    public ModelResponse complete(PromptRequest request) {
        String routeName = useCaseRoutes.getOrDefault(request.useCase(), "triage");
        return route(routeName, request);
    }
}
