package com.willow.application.port.in;

import com.willow.application.service.GitLabWebhookEvent;
import com.willow.application.service.WebhookIngestionResult;

public interface WebhookIngestionUseCase {

    WebhookIngestionResult ingest(GitLabWebhookEvent event);
}
