package com.willow.adapter.out.tracker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.domain.model.WorkItemDetails;
import com.willow.domain.port.out.TrackerPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.HttpClientErrorException;

import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class JiraAdapter implements TrackerPort {

    private static final Logger LOGGER = LoggerFactory.getLogger(JiraAdapter.class);
    private static final Pattern WORK_ITEM_KEY = Pattern.compile("[A-Z]{2,10}-\\d+");

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final String baseUrl;
    private final String acceptanceCriteriaField;

    @Autowired
    public JiraAdapter(
            @Value("${willow.jira.base-url:${JIRA_BASE_URL:}}") String baseUrl,
            @Value("${willow.jira.username:${JIRA_USERNAME:}}") String username,
            @Value("${willow.jira.api-token:${JIRA_API_TOKEN:}}") String apiToken,
            @Value("${willow.jira.enabled:${JIRA_ENABLED:false}}") boolean enabled,
            @Value("${willow.jira.acceptance-criteria-field:customfield_10000}") String acceptanceCriteriaField,
            ObjectMapper objectMapper) {
        this(buildClient(baseUrl, username, apiToken), objectMapper,
                enabled && baseUrl != null && !baseUrl.isBlank(), baseUrl, acceptanceCriteriaField);
    }

    public JiraAdapter(String baseUrl, String username, String apiToken, boolean enabled) {
        this(buildClient(baseUrl, username, apiToken), new ObjectMapper(),
                enabled && baseUrl != null && !baseUrl.isBlank(), baseUrl, "customfield_10000");
    }

    public JiraAdapter(RestClient restClient, ObjectMapper objectMapper, boolean enabled) {
        this(restClient, objectMapper, enabled, "", "customfield_10000");
    }

    public JiraAdapter(RestClient restClient, ObjectMapper objectMapper, boolean enabled,
                       String baseUrl, String acceptanceCriteriaField) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.acceptanceCriteriaField = acceptanceCriteriaField;
    }

    public JiraAdapter(RestClient restClient, boolean enabled) {
        this(restClient, new ObjectMapper(), enabled);
    }

    private static RestClient buildClient(String baseUrl, String username, String apiToken) {
        RestClient.Builder builder = RestClient.builder();
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl.replaceAll("/+$", ""));
        }
        if (username != null && !username.isBlank() && apiToken != null) {
            String credentials = Base64.getEncoder().encodeToString(
                    (username + ":" + apiToken).getBytes(StandardCharsets.UTF_8));
            builder.defaultHeader("Authorization", "Basic " + credentials);
        }
        return builder.defaultHeader("Accept", MediaType.APPLICATION_JSON_VALUE).build();
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public Optional<WorkItemDetails> findWorkItemByKey(String key) {
        if (!enabled || key == null || key.isBlank()) return Optional.empty();
        try {
            String body = restClient.get()
                    .uri("/rest/api/3/issue/{key}", key)
                    .retrieve()
                    .body(String.class);
            JsonNode n = objectMapper.readTree(body == null ? "{}" : body);
            JsonNode fields = n.path("fields");
            String acceptance = adfText(fields.path(acceptanceCriteriaField));
            String webUrl = baseUrl.isBlank() ? null : baseUrl + "/browse/" + n.path("key").asText(key);
            return Optional.of(new WorkItemDetails(
                    n.path("key").asText(key),
                    fields.path("summary").asText(null),
                    adfText(fields.path("description")),
                    acceptance,
                    fields.path("status").path("name").asText(null),
                    webUrl));
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to retrieve Jira issue " + key, e);
        }
    }

    private static String adfText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (node.isTextual()) return node.asText();
        StringBuilder text = new StringBuilder();
        appendAdfText(node, text);
        return text.isEmpty() ? null : text.toString().strip();
    }

    private static void appendAdfText(JsonNode node, StringBuilder text) {
        if (node.isObject()) {
            if ("text".equals(node.path("type").asText())) {
                text.append(node.path("text").asText());
            } else if ("hardBreak".equals(node.path("type").asText())) {
                text.append('\n');
            }
            JsonNode content = node.path("content");
            if (content.isArray()) {
                for (JsonNode child : content) appendAdfText(child, text);
            }
            if ("paragraph".equals(node.path("type").asText())) text.append('\n');
        } else if (node.isArray()) {
            for (JsonNode child : node) appendAdfText(child, text);
        }
    }

    @Override
    public Optional<String> extractWorkItemKey(String text) {
        if (text == null) return Optional.empty();
        Matcher matcher = WORK_ITEM_KEY.matcher(text);
        return matcher.find() ? Optional.of(matcher.group()) : Optional.empty();
    }

    @Override
    public void linkMergeRequest(String workItemKey, String mrUrl, String mrTitle) {
        if (!enabled) return;
        java.util.Map<String, Object> body = java.util.Map.of("body",
                java.util.Map.of("type", "doc", "version", 1, "content",
                        java.util.List.of(java.util.Map.of("type", "paragraph", "content",
                                java.util.List.of(java.util.Map.of("type", "text",
                                        "text", "Merge request: " + mrTitle + " " + mrUrl))))));
        restClient.post()
                .uri("/rest/api/3/issue/{key}/comment", workItemKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toBodilessEntity();
        LOGGER.info("Linked MR to Jira work item: key={}, mrUrl={}", workItemKey, mrUrl);
    }

    @Override
    public void transitionStatusIfConfigured(String workItemKey, String targetStatus) {
        if (!enabled || targetStatus == null || targetStatus.isBlank()) return;
        try {
            String body = restClient.get()
                    .uri("/rest/api/3/issue/{key}/transitions", workItemKey)
                    .retrieve()
                    .body(String.class);
            JsonNode n = objectMapper.readTree(body == null ? "{}" : body);
            for (JsonNode transition : n.path("transitions")) {
                if (targetStatus.equalsIgnoreCase(transition.path("name").asText())) {
                    java.util.Map<String, Object> payload = java.util.Map.of("transition",
                            java.util.Map.of("id", transition.path("id").asText()));
                    restClient.post()
                            .uri("/rest/api/3/issue/{key}/transitions", workItemKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(payload)
                            .retrieve()
                            .toBodilessEntity();
                    LOGGER.info("Transitioned Jira work item: key={}, status={}", workItemKey, targetStatus);
                    return;
                }
            }
            throw new IllegalStateException("No Jira transition named '" + targetStatus + "' for " + workItemKey);
        } catch (HttpClientErrorException.NotFound e) {
            throw new IllegalStateException("Jira issue not found: " + workItemKey, e);
        } catch (Exception e) {
            if (e instanceof IllegalStateException stateException
                    && stateException.getMessage() != null
                    && stateException.getMessage().startsWith("No Jira transition")) {
                throw stateException;
            }
            throw new IllegalStateException("Failed to transition Jira issue " + workItemKey, e);
        }
    }
}
