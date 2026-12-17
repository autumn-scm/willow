package com.willow.adapter.in.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.adapter.config.ConfigurationValueNormalizer;
import com.willow.application.port.in.WebhookIngestionUseCase;
import com.willow.application.service.GitLabWebhookEvent;
import com.willow.application.service.WebhookIngestionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.security.GeneralSecurityException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@RestController
@RequestMapping("/api/webhooks")
public class WebhookController {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebhookController.class);
    private static final Duration SIGNATURE_MAX_AGE = Duration.ofMinutes(5);
    private static final String SIGNATURE_ALGORITHM = "HmacSHA256";

    private final ObjectMapper objectMapper;
    private final WebhookIngestionUseCase ingestionUseCase;
    private final byte[] webhookSecret;
    private final String webhookSigningToken;

    public WebhookController(
            ObjectMapper objectMapper,
            WebhookIngestionUseCase ingestionUseCase,
            @Value("${willow.security.gitlab-webhook-secret:}") String webhookSecret,
            @Value("${willow.security.gitlab-webhook-signing-token:}") String webhookSigningToken) {
        this.objectMapper = objectMapper;
        this.ingestionUseCase = ingestionUseCase;
        String normalizedSecret = ConfigurationValueNormalizer.unquote(webhookSecret);
        this.webhookSecret = normalizedSecret == null
                ? new byte[0] : normalizedSecret.getBytes(StandardCharsets.UTF_8);
        this.webhookSigningToken = ConfigurationValueNormalizer.unquote(webhookSigningToken);
    }

    @PostMapping(path = "/gitlab", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> receiveGitLabWebhook(
            @RequestHeader(value = "X-Gitlab-Token", required = false) String token,
            @RequestHeader(value = "X-Gitlab-Event", required = false) String eventType,
            @RequestHeader(value = "X-Gitlab-Event-UUID", required = false) String eventUuid,
            @RequestHeader(value = "webhook-id", required = false) String webhookId,
            @RequestHeader(value = "webhook-timestamp", required = false) String webhookTimestamp,
            @RequestHeader(value = "webhook-signature", required = false) String webhookSignature,
            @RequestBody byte[] rawBodyBytes) {
        if (!validAuthentication(token, webhookId, webhookTimestamp, webhookSignature, rawBodyBytes)) {
            LOGGER.warn("Rejected GitLab webhook: invalid authentication (event={})", eventType);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        String rawBody = new String(rawBodyBytes, StandardCharsets.UTF_8);
        JsonNode payload;
        try {
            payload = objectMapper.readTree(rawBody);
        } catch (JsonProcessingException exception) {
            LOGGER.warn("Rejected GitLab webhook: malformed JSON payload (event={})", eventType);
            return ResponseEntity.badRequest().build();
        }
        if (payload == null || !payload.isObject()) {
            LOGGER.warn("Rejected GitLab webhook: payload is not a JSON object (event={})", eventType);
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

    private boolean validAuthentication(
            String token,
            String webhookId,
            String webhookTimestamp,
            String webhookSignature,
            byte[] rawBody) {
        if (webhookSignature != null) {
            return validSignature(webhookId, webhookTimestamp, webhookSignature, rawBody);
        }
        return validToken(token);
    }

    private boolean validToken(String token) {
        return token != null
                && webhookSecret.length != 0
                && MessageDigest.isEqual(webhookSecret, token.getBytes(StandardCharsets.UTF_8));
    }

    private boolean validSignature(String webhookId, String webhookTimestamp, String signatures, byte[] rawBody) {
        if (webhookSigningToken == null || webhookSigningToken.isBlank()
                || !webhookSigningToken.startsWith("whsec_")
                || webhookId == null || webhookId.isBlank()
                || webhookTimestamp == null || signatures == null || signatures.isBlank()) {
            return false;
        }

        Instant timestamp;
        try {
            timestamp = Instant.ofEpochSecond(Long.parseLong(webhookTimestamp));
        } catch (NumberFormatException | DateTimeException exception) {
            return false;
        }
        Instant now = Instant.now();
        if (timestamp.isBefore(now.minus(SIGNATURE_MAX_AGE))
                || timestamp.isAfter(now.plus(SIGNATURE_MAX_AGE))) {
            return false;
        }

        try {
            byte[] encodedKey = Base64.getDecoder().decode(webhookSigningToken.substring("whsec_".length()));
            Mac mac = Mac.getInstance(SIGNATURE_ALGORITHM);
            mac.init(new SecretKeySpec(encodedKey, SIGNATURE_ALGORITHM));
            mac.update((webhookId + "." + webhookTimestamp + ".").getBytes(StandardCharsets.UTF_8));
            String expected = "v1," + Base64.getEncoder().encodeToString(mac.doFinal(rawBody));
            byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
            boolean matched = false;
            for (String signature : signatures.trim().split("\\s+")) {
                matched |= MessageDigest.isEqual(expectedBytes, signature.getBytes(StandardCharsets.UTF_8));
            }
            return matched;
        } catch (IllegalArgumentException exception) {
            return false;
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", exception);
        }
    }

    private static GitLabWebhookEvent toEvent(
            String eventType,
            String eventUuid,
            String rawBody,
            JsonNode payload) {
        JsonNode attributes = payload.path("object_attributes");
        JsonNode changes = payload.path("changes");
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
                labelChanges.isObject(),
                changes.has("title") || changes.has("description"),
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
                firstText(payload.at("/merge_request/iid"), attributes.path("merge_request_iid")),
                firstText(attributes.path("ref"), payload.path("ref")),
                text(payload.at("/project/path_with_namespace")),
                text(payload.at("/project/web_url")),
                text(attributes.path("source_branch")),
                text(attributes.at("/last_commit/message")));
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
