package com.dezxxx.webhook.metrics;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

// answers by status come from http.server.requests; these say what happened to the notification itself
@Component
public class WebhookMetrics {

    public static final String RESULT_ACCEPTED = "accepted";
    public static final String RESULT_DUPLICATE = "duplicate";
    public static final String RESULT_UNKNOWN = "unknown";
    public static final String RESULT_REJECTED = "rejected";

    public static final String CAUSE_SIZE = "size";
    public static final String CAUSE_SIGNATURE = "signature";
    public static final String CAUSE_TIMESTAMP = "timestamp";

    private final MeterRegistry registry;

    // a scrape counts the unsent rows: a growing number means Kafka is not taking the events
    public WebhookMetrics(MeterRegistry registry, OutboxEventRepository outboxEventRepository,
                          WebhookReceiverProperties receiverProperties) {
        this.registry = registry;
        Gauge.builder("outbox.unsent", outboxEventRepository, OutboxEventRepository::countUnsent)
                .description("Events in outbox_events not yet confirmed by Kafka")
                .register(registry);
        Gauge.builder("outbox.failed", outboxEventRepository, OutboxEventRepository::countFailed)
                .description("Events in outbox_events set aside: their payload cannot be decoded")
                .register(registry);
        receiverProperties.providers().keySet().forEach(this::registerAlertCounters);
    }

    // a rolled back transaction stored nothing, so it is not counted
    public void receivedAfterCommit(String provider, String result) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                receivedCounter(provider, result).increment();
            }
        });
    }

    public void rejected(String provider, String cause) {
        receivedCounter(provider, RESULT_REJECTED).increment();
        rejectedCounter(provider, cause).increment();
    }

    // increase() in an alert does not see a counter that appears with 1 already in it
    private void registerAlertCounters(String provider) {
        receivedCounter(provider, RESULT_UNKNOWN);
        rejectedCounter(provider, CAUSE_SIGNATURE);
        rejectedCounter(provider, CAUSE_TIMESTAMP);
    }

    private Counter receivedCounter(String provider, String result) {
        return Counter.builder("webhook.received")
                .description("Handled requests: accepted, a repeat of a stored one, not understood, or refused by the signature filter")
                .tag("provider", provider)
                .tag("result", result)
                .register(registry);
    }

    private Counter rejectedCounter(String provider, String cause) {
        return Counter.builder("webhook.rejected")
                .description("Notifications refused by the signature filter, nothing stored")
                .tag("provider", provider)
                .tag("cause", cause)
                .register(registry);
    }
}
