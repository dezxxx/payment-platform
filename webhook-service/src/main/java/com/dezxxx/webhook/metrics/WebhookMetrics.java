package com.dezxxx.webhook.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

// webhook answers by status come from http.server.requests, the breaker from resilience4j_circuitbreaker_*
@Component
@RequiredArgsConstructor
public class WebhookMetrics {

    public static final String DEPOSIT = "deposit";
    public static final String WITHDRAWAL = "withdrawal";

    private final MeterRegistry registry;

    public void bankAccepted(String operation) {
        bankCallEnded(operation, "accepted");
    }

    public void bankRefused(String operation) {
        bankCallEnded(operation, "refused");
    }

    public void bankUnavailable(String operation) {
        bankCallEnded(operation, "unavailable");
    }

    public void bankOutcomeUnknown(String operation) {
        bankCallEnded(operation, "unknown");
    }

    public void failedAsBankUnavailable(String operation) {
        Counter.builder("webhook.bank.unavailable.failures")
                .description("Operations ended with PROVIDER_UNAVAILABLE after the retries")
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

    public void deadLettered(String topic) {
        Counter.builder("webhook.events.dead.letter")
                .description("Requests put into <topic>-dlt: the bank's outcome is unknown or the event is broken")
                .tag("topic", topic)
                .register(registry)
                .increment();
    }

    // every attempt is counted, a retry too: unavailable and unknown show how often the bank fails
    private void bankCallEnded(String operation, String result) {
        Counter.builder("webhook.bank.calls")
                .description("Calls to the bank by how they ended: accepted, refused, unavailable, unknown")
                .tag("operation", operation)
                .tag("result", result)
                .register(registry)
                .increment();
    }

    private void webhookRejected(String reason) {
        Counter.builder("webhook.rejected")
                .description("Webhooks refused by the signature filter, before the controller")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }
}
