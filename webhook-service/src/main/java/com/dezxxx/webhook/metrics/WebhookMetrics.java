package com.dezxxx.webhook.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

// webhook answers by status come from http.server.requests
@Component
@RequiredArgsConstructor
public class WebhookMetrics {

    public static final String DEPOSIT = "deposit";
    public static final String WITHDRAWAL = "withdrawal";

    private final MeterRegistry registry;

    public void published(String operation, String status) {
        Counter.builder("webhook.outcomes.published")
                .description("Provider notifications published as PaymentStatusUpdated and confirmed by Kafka")
                .tag("operation", operation)
                .tag("status", status)
                .register(registry)
                .increment();
    }

    // the provider repeats the notification after the 503; a growing count means Kafka is down
    public void notPublished(String operation) {
        Counter.builder("webhook.outcomes.not.published")
                .description("Provider notifications answered 503: Kafka did not confirm the event")
                .tag("operation", operation)
                .register(registry)
                .increment();
    }

    public void signatureRejected() {
        webhookRejected("signature");
    }

    public void bodyTooLarge() {
        webhookRejected("body_too_large");
    }

    private void webhookRejected(String reason) {
        Counter.builder("webhook.rejected")
                .description("Webhooks refused by the signature filter, before the controller")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }
}
