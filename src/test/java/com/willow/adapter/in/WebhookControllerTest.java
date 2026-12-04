package com.willow.adapter.in;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.willow.adapter.in.web.WebhookController;
import com.willow.application.port.in.WebhookIngestionUseCase;
import com.willow.application.service.WebhookIngestionResult;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebhookControllerTest {

    @Test
    void acceptsQuotedDotEnvSigningTokenAndValidGitLabSignature() throws Exception {
        String signingToken = "whsec_" + Base64.getEncoder().encodeToString("test-key".getBytes(StandardCharsets.UTF_8));
        String webhookId = "message-123";
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        byte[] body = """
                {"project":{"id":12},"object_attributes":{"action":"open","iid":4}}
                """.getBytes(StandardCharsets.UTF_8);
        String signature = signature(signingToken, webhookId, timestamp, body);
        WebhookIngestionUseCase ingestionUseCase = mock(WebhookIngestionUseCase.class);
        when(ingestionUseCase.ingest(any())).thenReturn(WebhookIngestionResult.ACCEPTED);
        WebhookController controller = new WebhookController(
                new ObjectMapper(), ingestionUseCase, "", "\"" + signingToken + "\"");

        var response = controller.receiveGitLabWebhook(
                null, "Issue Hook", "delivery-1", webhookId, timestamp, signature, body);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
    }

    @Test
    void rejectsModifiedBodyAndStaleGitLabSignatures() throws Exception {
        String signingToken = "whsec_" + Base64.getEncoder().encodeToString("test-key".getBytes(StandardCharsets.UTF_8));
        String webhookId = "message-123";
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        byte[] originalBody = "{}".getBytes(StandardCharsets.UTF_8);
        String signature = signature(signingToken, webhookId, timestamp, originalBody);
        WebhookController controller = new WebhookController(
                new ObjectMapper(), mock(WebhookIngestionUseCase.class), "", signingToken);

        var modifiedBodyResponse = controller.receiveGitLabWebhook(
                null, "Issue Hook", "delivery-1", webhookId, timestamp, signature,
                "{\"modified\":true}".getBytes(StandardCharsets.UTF_8));
        var staleResponse = controller.receiveGitLabWebhook(
                null, "Issue Hook", "delivery-1", webhookId,
                Long.toString(Instant.now().minusSeconds(600).getEpochSecond()), signature, originalBody);

        assertThat(modifiedBodyResponse.getStatusCode().value()).isEqualTo(401);
        assertThat(staleResponse.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void retainsLegacySecretTokenAuthentication() {
        WebhookIngestionUseCase ingestionUseCase = mock(WebhookIngestionUseCase.class);
        when(ingestionUseCase.ingest(any())).thenReturn(WebhookIngestionResult.ACCEPTED);
        WebhookController controller = new WebhookController(
                new ObjectMapper(), ingestionUseCase, "\"legacy-secret\"", "");

        var response = controller.receiveGitLabWebhook(
                "legacy-secret", "Ping", "delivery-1", null, null, null, "{}".getBytes(StandardCharsets.UTF_8));

        assertThat(response.getStatusCode().value()).isEqualTo(202);
    }

    private static String signature(String signingToken, String webhookId, String timestamp, byte[] body)
            throws Exception {
        byte[] key = Base64.getDecoder().decode(signingToken.substring("whsec_".length()));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update((webhookId + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
        return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(body));
    }
}
