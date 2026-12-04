package com.willow.domain.model;

import java.util.Set;

public record WebhookDeduplicationResult(boolean deliveryClaimed, Set<String> claimedSemanticKeys) {

    public WebhookDeduplicationResult {
        claimedSemanticKeys = Set.copyOf(claimedSemanticKeys);
    }
}
