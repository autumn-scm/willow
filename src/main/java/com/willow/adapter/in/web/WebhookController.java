package com.willow.adapter.in.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.application.port.in.WebhookIngestionUseCase;
import com.willow.application.service.GitLabWebhookEvent;
import com.willow.application.service.WebhookIngestionResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/api/webhooks")
public class WebhookController {

    private final ObjectMapper objectMapper;
    private final WebhookIngestionUseCase ingestionUseCase;
    private final byte[] webhookSecret;

    public WebhookController(
            ObjectMapper objectMapper,
            WebhookIngestionUseCase ingestionUseCase,
            @Value("${willow.security.gitlab-webhook-secret:}") String webhookSecret) {
        this.objectMapper = objectMapper;
        this.ingestionUseCase = ingestionUseCase;
        this.webhookSecret = webhookSecret.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping(path = "/gitlab", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> receiveGitLabWebhook(
            @RequestHeader(value = "X-Gitlab-Token", required = false) String token,
            @RequestHeader(value = "X-Gitlab-Event", required = false) String eventType,
            @RequestHeader(value = "X-Gitlab-Event-UUID", required = false) String eventUuid,
            @RequestBody String rawBody) {
        if (!validToken(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        JsonNode payload;
        try {
            payload = objectMapper.readTree(rawBody);
        } catch (JsonProcessingException exception) {
            return ResponseEntity.badRequest().build();
        }
        if (payload == null || !payload.isObject()) {
            return ResponseEntity.badRequest().build();
        }

        WebhookIngestionResult result = ingestionUseCase.ingest(
                toEvent(eventType, eventUuid, rawBody, payload));
        return switch (result) {
            case ACCEPTED -> ResponseEntity.accepted().build();
            case IGNORED -> ResponseEntity.ok().build();
            case INVALID_REQUEST -> ResponseEntity.badRequest().build();
        };
    }

    private boolean validToken(String token) {
        return token != null
                && webhookSecret.length > 0
                && MessageDigest.isEqual(webhookSecret, token.getBytes(StandardCharsets.UTF_8));
    }

    private static GitLabWebhookEvent toEvent(
            String eventType,
            String eventUuid,
            String rawBody,
            JsonNode payload) {
        JsonNode attributes = payload.path("object_attributes");
        JsonNode labelChanges = payload.at("/changes/labels");
        JsonNode currentLabels = labelChanges.path("current");
        if (!currentLabels.isArray()) {
            currentLabels = payload.path("labels");
        }
        if (!currentLabels.isArray()) {
            currentLabels = attributes.path("labels");
        }

        return new GitLabWebhookEvent(
                eventType,
                eventUuid,
                rawBody,
                firstText(payload.at("/project/id"), payload.path("project_id"),
                        attributes.path("project_id")),
                firstText(payload.at("/user/username"), payload.path("user_username"),
                        payload.at("/object_attributes/user/username")),
                text(attributes.path("action")),
                text(attributes.path("iid")),
                labels(currentLabels),
                labels(labelChanges.path("previous")),
                labelChanges.path("previous").isArray(),
                firstText(attributes.path("noteable_iid"), payload.at("/merge_request/iid"),
                        attributes.path("iid")),
                firstText(attributes.at("/last_commit/id"), attributes.path("last_commit_id"),
                        attributes.path("checkout_sha")),
                text(attributes.path("oldrev")),
                text(attributes.path("noteable_type")),
                text(attributes.path("note")),
                text(attributes.path("id")),
                text(attributes.path("discussion_id")),
                text(attributes.path("status")),
                text(attributes.path("id")),
                text(payload.at("/merge_request/iid")));
    }

    private static List<String> labels(JsonNode labels) {
        List<String> names = new ArrayList<>();
        if (labels.isArray()) {
            labels.forEach(label -> {
                String name = firstText(label.path("title"), label.path("name"));
                if (name != null) {
                    names.add(name);
                }
            });
        }
        return names;
    }

    private static String firstText(JsonNode... nodes) {
        for (JsonNode node : nodes) {
            String value = text(node);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() || node.asText().isBlank()
                ? null
                : node.asText();
    }
}
