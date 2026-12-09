package com.dezxxx.webhook.unit.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.webhook.metrics.WebhookMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("WebhookMetrics: one counter per outcome, the names the dashboard and the alerts read")
class WebhookMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final WebhookMetrics metrics = new WebhookMetrics(registry);

    @Test
    @DisplayName("given two deposit successes and a payout failure, when counting, then webhook.outcomes.published by operation and status")
    void countsPublishedOutcomes() {
        // when
        metrics.published(WebhookMetrics.DEPOSIT, "SUCCESS");
        metrics.published(WebhookMetrics.DEPOSIT, "SUCCESS");
        metrics.published(WebhookMetrics.WITHDRAWAL, "FAILED");

        // then
        assertThat(published(WebhookMetrics.DEPOSIT, "SUCCESS")).isEqualTo(2);
        assertThat(published(WebhookMetrics.WITHDRAWAL, "FAILED")).isEqualTo(1);
    }

    @Test
    @DisplayName("given an unpublished payout and two rejected webhooks, when counting, then each in its own counter")
    void countsFailuresAndRejections() {
        // when
        metrics.notPublished(WebhookMetrics.WITHDRAWAL);
        metrics.signatureRejected();
        metrics.bodyTooLarge();

        // then
        assertThat(registry.get("webhook.outcomes.not.published").tag("operation", WebhookMetrics.WITHDRAWAL)
                .counter().count()).isEqualTo(1);
        assertThat(registry.get("webhook.rejected").tag("reason", "signature").counter().count()).isEqualTo(1);
        assertThat(registry.get("webhook.rejected").tag("reason", "body_too_large").counter().count()).isEqualTo(1);
    }

    private double published(String operation, String status) {
        return registry.get("webhook.outcomes.published").tag("operation", operation).tag("status", status)
                .counter().count();
    }
}
