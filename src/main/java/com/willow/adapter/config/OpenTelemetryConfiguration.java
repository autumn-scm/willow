package com.willow.adapter.config;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class OpenTelemetryConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "willow.observability.otlp.enabled", havingValue = "true", matchIfMissing = true)
    SdkTracerProvider willowTracerProvider(
            @Value("${willow.observability.otlp.endpoint}")
            String endpoint) {
        OtlpGrpcSpanExporter exporter = OtlpGrpcSpanExporter.builder()
                .setEndpoint(endpoint)
                .setTimeout(Duration.ofSeconds(5))
                .build();
        return SdkTracerProvider.builder()
                .setResource(Resource.getDefault().toBuilder()
                        .put(AttributeKey.stringKey("service.name"), "willow")
                        .build())
                .addSpanProcessor(BatchSpanProcessor.builder(exporter).build())
                .build();
    }

    @Bean
    @ConditionalOnProperty(name = "willow.observability.otlp.enabled", havingValue = "true", matchIfMissing = true)
    OpenTelemetry willowOpenTelemetry(SdkTracerProvider tracerProvider) {
        return OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build();
    }

    @Bean
    @ConditionalOnProperty(name = "willow.observability.otlp.enabled", havingValue = "false")
    OpenTelemetry disabledWillowOpenTelemetry() {
        return OpenTelemetry.noop();
    }

    @Bean
    Tracer willowTracer(OpenTelemetry openTelemetry) {
        return openTelemetry.getTracer("com.willow");
    }
}
