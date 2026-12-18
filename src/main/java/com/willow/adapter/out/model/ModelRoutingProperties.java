package com.willow.adapter.out.model;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;
import java.util.Objects;

@ConfigurationProperties(prefix = "willow.models")
public record ModelRoutingProperties(
        Map<String, Provider> providers,
        Map<String, Route> routing
) {
    public ModelRoutingProperties {
        providers = providers == null ? Map.of() : Map.copyOf(providers);
        routing = routing == null ? Map.of() : Map.copyOf(routing);
    }

    public record Provider(String type, String baseUrl, String apiKey) {
        public Provider {
            if (type == null || type.isBlank()) {
                throw new IllegalArgumentException("Model provider type must not be blank");
            }
            baseUrl = Objects.requireNonNullElse(baseUrl, "");
            if (baseUrl.isBlank()) {
                baseUrl = "http://localhost:11434";
            }
            apiKey = Objects.requireNonNullElse(apiKey, "");
        }
    }

    public record Route(
            String provider,
            String model,
            double costEurPer1kIn,
            double costEurPer1kOut,
            String reasoningEffort,
            Integer reasoningTokenAllowance
    ) {

        private static final java.util.Set<String> REASONING_EFFORTS =
                java.util.Set.of("none", "minimal", "low", "medium", "high");

        public Route {
            if (reasoningTokenAllowance == null) {
                reasoningTokenAllowance = 0;
            }
            if (reasoningTokenAllowance < 0 || reasoningTokenAllowance > 200_000) {
                throw new IllegalArgumentException("Model route reasoningTokenAllowance must be 0 to 200000");
            }
            reasoningEffort = reasoningEffort == null || reasoningEffort.isBlank()
                    ? null
                    : reasoningEffort.strip().toLowerCase(java.util.Locale.ROOT);
            if (reasoningEffort != null && !REASONING_EFFORTS.contains(reasoningEffort)) {
                throw new IllegalArgumentException("Model route reasoningEffort must be one of "
                        + REASONING_EFFORTS + ", not '" + reasoningEffort + "'");
            }
            if (provider == null || provider.isBlank()) {
                throw new IllegalArgumentException("Model route provider must not be blank");
            }
            if (model == null || model.isBlank()) {
                throw new IllegalArgumentException("Model route model must not be blank");
            }
            if (!Double.isFinite(costEurPer1kIn) || costEurPer1kIn < 0
                    || !Double.isFinite(costEurPer1kOut) || costEurPer1kOut < 0) {
                throw new IllegalArgumentException("EUR token prices must be finite and non-negative");
            }
        }
    }
}
