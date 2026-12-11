package com.willow.adapter.in.web;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class WillowMetricsRegistrar {

    public WillowMetricsRegistrar(MeterRegistry meterRegistry, JdbcClient jdbcClient) {
        Gauge.builder("willow.kpi.cost.eur", jdbcClient,
                        client -> client.sql("SELECT COALESCE(SUM(cost_eur), 0) FROM kpi_logs")
                                .query(Double.class).single())
                .description("Total recorded Willow job cost")
                .register(meterRegistry);
        Gauge.builder("willow.kpi.guardrail.redactions", jdbcClient,
                        client -> client.sql("""
                                SELECT COALESCE(SUM(metric_value), 0)
                                FROM kpi_feedback_events
                                WHERE metric_type = 'GUARDRAIL_REDACTION'
                                """).query(Double.class).single())
                .description("Count of guardrail redaction matches")
                .register(meterRegistry);
        Gauge.builder("willow.kpi.runs", jdbcClient,
                        client -> client.sql("SELECT COUNT(*) FROM kpi_logs")
                                .query(Double.class).single())
                .description("Total Willow job runs")
                .register(meterRegistry);
    }
}
