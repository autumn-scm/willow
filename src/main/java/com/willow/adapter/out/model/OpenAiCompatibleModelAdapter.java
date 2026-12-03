package com.willow.adapter.out.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.port.out.PromptRequest;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class OpenAiCompatibleModelAdapter implements ModelProviderAdapter {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    OpenAiCompatibleModelAdapter(String baseUrl, String apiKey, ObjectMapper objectMapper) {
        this(createClient(baseUrl, apiKey), objectMapper);
    }

    OpenAiCompatibleModelAdapter(RestClient restClient, ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    private static RestClient createClient(String baseUrl, String apiKey) {
        RestClient.Builder builder = RestClient.builder()
                .baseUrl(baseUrl.replaceAll("/+$", ""));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.defaultHeader("Authorization", "Bearer " + apiKey);
        }
        return builder.defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE).build();
    }

    @Override
    public ProviderModelResponse complete(PromptRequest request, String modelName) {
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
            long latency = (System.nanoTime() - started) / 1_000_000;
            return new ProviderModelResponse(content, inputTokens, outputTokens, latency);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid OpenAI-compatible model response", e);
        }
    }

    private static int requiredTokenCount(JsonNode usage, String field) {
        JsonNode count = usage.path(field);
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < 0) {
            throw new IllegalStateException("OpenAI-compatible response is missing valid " + field);
        }
        return count.asInt();
    }
}
