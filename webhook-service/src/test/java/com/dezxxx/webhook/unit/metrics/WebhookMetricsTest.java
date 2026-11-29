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
    @DisplayName("given every bank answer once and a deposit accepted twice, when counting, then webhook.bank.calls by operation and result")
    void countsBankCalls() {
        // when
        metrics.bankAccepted(WebhookMetrics.DEPOSIT);
        metrics.bankAccepted(WebhookMetrics.DEPOSIT);
        metrics.bankRefused(WebhookMetrics.DEPOSIT);
        metrics.bankUnavailable(WebhookMetrics.WITHDRAWAL);
        metrics.bankOutcomeUnknown(WebhookMetrics.WITHDRAWAL);

        // then
        assertThat(bankCalls(WebhookMetrics.DEPOSIT, "accepted")).isEqualTo(2);
        assertThat(bankCalls(WebhookMetrics.DEPOSIT, "refused")).isEqualTo(1);
        assertThat(bankCalls(WebhookMetrics.WITHDRAWAL, "unavailable")).isEqualTo(1);
        assertThat(bankCalls(WebhookMetrics.WITHDRAWAL, "unknown")).isEqualTo(1);
    }

    @Test
    @DisplayName("given a PROVIDER_UNAVAILABLE failure, a dead letter and two rejected webhooks, when counting, then each in its own counter")
    void countsFailuresAndRejections() {
        // when
        metrics.failedAsBankUnavailable(WebhookMetrics.WITHDRAWAL);
        metrics.deadLettered("deposit-requested");
        metrics.signatureRejected();
        metrics.bodyTooLarge();

        // then
        assertThat(registry.get("webhook.bank.unavailable.failures").tag("operation", WebhookMetrics.WITHDRAWAL)
                .counter().count()).isEqualTo(1);
        assertThat(registry.get("webhook.events.dead.letter").tag("topic", "deposit-requested")
                .counter().count()).isEqualTo(1);
        assertThat(registry.get("webhook.rejected").tag("reason", "signature").counter().count()).isEqualTo(1);
        assertThat(registry.get("webhook.rejected").tag("reason", "body_too_large").counter().count()).isEqualTo(1);
    }

    private double bankCalls(String operation, String result) {
        return registry.get("webhook.bank.calls").tag("operation", operation).tag("result", result).counter().count();
    }
}
