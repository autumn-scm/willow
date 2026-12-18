package com.willow.adapter.out.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.port.out.PromptRequest;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class OllamaModelAdapter implements ModelProviderAdapter {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    OllamaModelAdapter(String baseUrl, ObjectMapper objectMapper) {
        this(createClient(baseUrl), objectMapper);
    }

    OllamaModelAdapter(RestClient restClient, ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    private static RestClient createClient(String baseUrl) {
        return RestClient.builder()
                .baseUrl(baseUrl.replaceAll("/+$", ""))
                .defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    @Override
    public ProviderModelResponse complete(PromptRequest request, ModelRoutingProperties.Route route) {
        long started = System.nanoTime();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", route.model());
        body.put("messages", List.of(
                Map.of("role", "system", "content", request.systemPrompt()),
                Map.of("role", "user", "content", request.userPrompt())));
        body.put("stream", false);
        body.put("options", Map.of(
                "temperature", request.temperature(),
                "num_predict", request.maxOutputTokens()));
        if (request.expectJson()) body.put("format", "json");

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
            String finishReason = response.path("done_reason").asText("").toLowerCase(java.util.Locale.ROOT);
            long latency = (System.nanoTime() - started) / 1_000_000;
            return new ProviderModelResponse(content, inputTokens, outputTokens, 0, finishReason, latency);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid Ollama model response", e);
        }
    }

    private static int requiredTokenCount(JsonNode response, String field) {
        JsonNode count = response.path(field);
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < 0) {
            throw new IllegalStateException("Ollama response is missing valid " + field);
        }
        return count.asInt();
    }
}
