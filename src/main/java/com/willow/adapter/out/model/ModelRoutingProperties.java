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
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new IllegalArgumentException("Model provider base URL must not be blank");
            }
            apiKey = Objects.requireNonNullElse(apiKey, "");
        }
    }

    public record Route(
            String provider,
            String model,
            double costEurPer1kIn,
            double costEurPer1kOut
    ) {
        public Route {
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
