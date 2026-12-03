package com.willow.adapter.out.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.model.BudgetExceededException;
import com.willow.domain.model.RunBudgetContext;
import com.willow.domain.port.out.ModelPort;
import com.willow.domain.port.out.ModelResponse;
import com.willow.domain.port.out.PromptRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class OpenAiCompatibleModelAdapter implements ModelPort {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String modelName;
    private final double costUsdPer1kIn;
    private final double costUsdPer1kOut;
    private final double usdToEurRate;

    @Autowired
    public OpenAiCompatibleModelAdapter(
            @Value("${willow.models.providers.corporate-gateway.base-url:https://llm-gateway.internal/v1}") String baseUrl,
            @Value("${willow.models.providers.corporate-gateway.api-key:}") String apiKey,
            @Value("${willow.billing.usd-to-eur-rate:0.92}") double usdToEurRate,
            @Value("${willow.models.routing.review-standard.model:default-coding-model}") String modelName,
            @Value("${willow.models.routing.review-standard.costUsdPer1kIn:0.001}") double costUsdPer1kIn,
            @Value("${willow.models.routing.review-standard.costUsdPer1kOut:0.003}") double costUsdPer1kOut,
            ObjectMapper objectMapper) {
        this(createClient(baseUrl, apiKey), objectMapper, modelName,
                costUsdPer1kIn, costUsdPer1kOut, usdToEurRate);
    }

    public OpenAiCompatibleModelAdapter(String baseUrl, String apiKey, String modelName,
                                        double costUsdPer1kIn, double costUsdPer1kOut,
                                        double usdToEurRate) {
        this(createClient(baseUrl, apiKey), new ObjectMapper(), modelName,
                costUsdPer1kIn, costUsdPer1kOut, usdToEurRate);
    }

    public OpenAiCompatibleModelAdapter(RestClient restClient, ObjectMapper objectMapper,
                                        String modelName, double costUsdPer1kIn,
                                        double costUsdPer1kOut, double usdToEurRate) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.modelName = modelName;
        if (!Double.isFinite(costUsdPer1kIn) || costUsdPer1kIn < 0
                || !Double.isFinite(costUsdPer1kOut) || costUsdPer1kOut < 0
                || !Double.isFinite(usdToEurRate) || usdToEurRate < 0) {
            throw new IllegalArgumentException("Model pricing and USD-to-EUR rate must be finite and non-negative");
        }
        this.costUsdPer1kIn = costUsdPer1kIn;
        this.costUsdPer1kOut = costUsdPer1kOut;
        this.usdToEurRate = usdToEurRate;
    }

    public OpenAiCompatibleModelAdapter(RestClient restClient, String modelName,
                                        double costUsdPer1kIn, double costUsdPer1kOut,
                                        double usdToEurRate) {
        this(restClient, new ObjectMapper(), modelName,
                costUsdPer1kIn, costUsdPer1kOut, usdToEurRate);
    }

    private static RestClient createClient(String baseUrl, String apiKey) {
        RestClient.Builder builder = RestClient.builder();
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl.replaceAll("/+$", ""));
        }
        if (apiKey != null && !apiKey.isBlank()) {
            builder.defaultHeader("Authorization", "Bearer " + apiKey);
        }
        return builder.defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE).build();
    }

    @Override
    public ModelResponse complete(PromptRequest request) {
        assertBudget();
        long started = System.nanoTime();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", modelName);
        body.put("messages", List.of(
                Map.of("role", "system", "content", request.systemPrompt()),
                Map.of("role", "user", "content", request.userPrompt())));
        body.put("max_tokens", request.maxOutputTokens());
        body.put("temperature", request.temperature());
        if (request.expectJson()) body.put("response_format", Map.of("type", "json_object"));

        String responseBody = restClient.post()
                .uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);

        try {
            JsonNode response = objectMapper.readTree(responseBody == null ? "{}" : responseBody);
            String content = response.path("choices").path(0).path("message").path("content").asText("");
            JsonNode usage = response.path("usage");
            int inputTokens = requiredTokenCount(usage, "prompt_tokens");
            int outputTokens = requiredTokenCount(usage, "completion_tokens");
            double costUsd = (inputTokens / 1000.0 * costUsdPer1kIn)
                    + (outputTokens / 1000.0 * costUsdPer1kOut);
            double costEur = costUsd * usdToEurRate;
            long latency = (System.nanoTime() - started) / 1_000_000;
            recordBudget(modelName, inputTokens, outputTokens, costEur);
            return new ModelResponse(content, "openai-compatible", modelName,
                    inputTokens, outputTokens, costEur, latency);
        } catch (Exception e) {
            if (e instanceof BudgetExceededException budget) throw budget;
            throw new IllegalStateException("Invalid OpenAI-compatible model response", e);
        }
    }

    private static int requiredTokenCount(JsonNode usage, String field) {
        JsonNode count = usage.path(field);
        if (!count.isIntegralNumber() || count.asInt() < 0) {
            throw new IllegalStateException("OpenAI-compatible response is missing valid " + field);
        }
        return count.asInt();
    }

    private static void assertBudget() {
        if (RunBudgetContext.CURRENT.isBound()) {
            RunBudgetContext.CURRENT.get().assertWithinBudget();
        }
    }

    private static void recordBudget(String modelName, int input, int output, double cost) {
        if (RunBudgetContext.CURRENT.isBound()) {
            RunBudgetContext.CURRENT.get().recordUsage(modelName, input, output, cost);
        }
    }
}
