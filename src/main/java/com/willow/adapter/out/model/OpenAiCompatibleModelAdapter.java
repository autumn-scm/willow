package com.willow.adapter.out.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.port.out.PromptRequest;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
    public ProviderModelResponse complete(PromptRequest request, ModelRoutingProperties.Route route) {
        long started = System.nanoTime();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", route.model());
        body.put("messages", List.of(
                Map.of("role", "system", "content", request.systemPrompt()),
                Map.of("role", "user", "content", request.userPrompt())));
        body.put("max_tokens", request.maxOutputTokens());
        body.put("temperature", request.temperature());
        if (request.expectJson()) body.put("response_format", Map.of("type", "json_object"));
        if (route.reasoningEffort() != null) body.put("reasoning_effort", route.reasoningEffort());

        String responseBody = restClient.post()
                .uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);

        try {
            JsonNode response = objectMapper.readTree(responseBody == null ? "{}" : responseBody);
            JsonNode choice = response.path("choices").path(0);
            String content = text(choice.path("message").path("content"));
            String finishReason = choice.path("finish_reason").asText("").toLowerCase(Locale.ROOT);
            JsonNode usage = response.path("usage");
            int inputTokens = requiredTokenCount(usage, "prompt_tokens");
            int completionTokens = requiredTokenCount(usage, "completion_tokens");
            // Some gateways leave hidden reasoning out of completion_tokens but count it in total_tokens; it is
            // billed as output either way, so it is added here for cost and budget.
            long hidden = Math.max(0L, usage.path("total_tokens").asLong(0) - inputTokens - completionTokens);
            int reported = Math.max(0, usage.path("completion_tokens_details").path("reasoning_tokens").asInt(0));
            int outputTokens = (int) Math.min(Integer.MAX_VALUE, completionTokens + hidden);
            int reasoningTokens = (int) Math.min(outputTokens, Math.max(reported, hidden));
            long latency = (System.nanoTime() - started) / 1_000_000;
            return new ProviderModelResponse(content, inputTokens, outputTokens, reasoningTokens, finishReason,
                    latency);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid OpenAI-compatible model response", e);
        }
    }

    /**
     * The answer text: a plain string, or a list of parts (as some gateways send for reasoning models), whose
     * text parts are joined and whose reasoning parts are left out.
     */
    private static String text(JsonNode content) {
        if (content.isTextual()) {
            return content.asText();
        }
        if (!content.isArray()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content) {
            if (part.isTextual()) {
                text.append(part.asText());
                continue;
            }
            String type = part.path("type").asText("text").toLowerCase(Locale.ROOT);
            if (part.path("thought").asBoolean(false) || type.contains("reasoning") || type.contains("thinking")) {
                continue;
            }
            text.append(part.path("text").asText(""));
        }
        return text.toString();
    }

    private static int requiredTokenCount(JsonNode usage, String field) {
        JsonNode count = usage.path(field);
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < 0) {
            throw new IllegalStateException("OpenAI-compatible response is missing valid " + field);
        }
        return count.asInt();
    }
}
