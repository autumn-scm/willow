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

import java.util.List;
import java.util.Map;

@Component
public class OllamaModelAdapter implements ModelPort {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String modelName;

    @Autowired
    public OllamaModelAdapter(
            @Value("${willow.models.providers.local-ollama.base-url:http://localhost:11434}") String baseUrl,
            @Value("${willow.models.routing.triage.model:qwen2.5-coder:7b}") String modelName,
            ObjectMapper objectMapper) {
        this(createClient(baseUrl), objectMapper, modelName);
    }

    public OllamaModelAdapter(String baseUrl, String modelName) {
        this(createClient(baseUrl), new ObjectMapper(), modelName);
    }

    public OllamaModelAdapter(RestClient restClient, ObjectMapper objectMapper, String modelName) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.modelName = modelName;
    }

    public OllamaModelAdapter(RestClient restClient, String modelName) {
        this(restClient, new ObjectMapper(), modelName);
    }

    private static RestClient createClient(String baseUrl) {
        RestClient.Builder builder = RestClient.builder();
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl.replaceAll("/+$", ""));
        }
        return builder.defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE).build();
    }

    @Override
    public ModelResponse complete(PromptRequest request) {
        assertBudget();
        long started = System.nanoTime();
        Map<String, Object> body = Map.of(
                "model", modelName,
                "messages", List.of(
                        Map.of("role", "system", "content", request.systemPrompt()),
                        Map.of("role", "user", "content", request.userPrompt())),
                "stream", false,
                "options", Map.of(
                        "temperature", request.temperature(),
                        "num_predict", request.maxOutputTokens()));
        if (request.expectJson()) {
            body = new java.util.LinkedHashMap<>(body);
            body.put("format", "json");
        }

        String responseBody = restClient.post()
                .uri("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);

        try {
            JsonNode response = objectMapper.readTree(responseBody == null ? "{}" : responseBody);
            String content = response.path("message").path("content").asText("");
            int inputTokens = requiredTokenCount(response, "prompt_eval_count");
            int outputTokens = requiredTokenCount(response, "eval_count");
            long latency = (System.nanoTime() - started) / 1_000_000;
            recordBudget(modelName, inputTokens, outputTokens, 0.0);
            return new ModelResponse(content, "ollama", modelName,
                    inputTokens, outputTokens, 0.0, latency);
        } catch (Exception e) {
            if (e instanceof BudgetExceededException budget) throw budget;
            throw new IllegalStateException("Invalid Ollama model response", e);
        }
    }

    private static int requiredTokenCount(JsonNode response, String field) {
        JsonNode count = response.path(field);
        if (!count.isIntegralNumber() || count.asInt() < 0) {
            throw new IllegalStateException("Ollama response is missing valid " + field);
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
