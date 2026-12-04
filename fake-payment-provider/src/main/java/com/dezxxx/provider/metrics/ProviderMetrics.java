package com.dezxxx.provider.metrics;

import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.WebhookDirection;
import com.dezxxx.provider.entity.WebhookEventType;
import com.dezxxx.provider.repository.WebhookRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class ProviderMetrics {

    private final MeterRegistry registry;
    private final WebhookRepository webhookRepository;

    // refreshOldestUndelivered() fills it, a scrape only reads it
    private final AtomicLong oldestUndeliveredSeconds = new AtomicLong();

    public ProviderMetrics(MeterRegistry registry, WebhookRepository webhookRepository) {
        this.registry = registry;
        this.webhookRepository = webhookRepository;
        Gauge.builder("provider.webhook.undelivered.oldest", oldestUndeliveredSeconds, AtomicLong::get)
                .description("How long the oldest undelivered webhook to a merchant has been waiting, 0 when there is none")
                .baseUnit("seconds")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${provider.metrics.refresh-interval}")
    public void refreshOldestUndelivered() {
        long seconds = webhookRepository.findOldestUndeliveredCreatedAt(WebhookDirection.OUTBOUND)
                .map(createdAt -> Duration.between(createdAt, Instant.now()).toSeconds())
                .orElse(0L);
        oldestUndeliveredSeconds.set(seconds);
    }

    // counted only when the database has kept the new status: a rolled back transaction is not counted
    public void operationFinishedAfterCommit(WebhookEventType type, OperationStatus status) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Counter.builder("provider.operations.finished")
                        .description("Operations that reached their final status, once per operation")
                        .tag("type", type.name())
                        .tag("status", status.name())
                        .register(registry)
                        .increment();
            }
        });
    }

    public void webhookDelivered() {
        webhookAttempt("delivered");
    }

    public void webhookDeliveryFailed() {
        webhookAttempt("failed");
    }

    private void webhookAttempt(String result) {
        Counter.builder("provider.webhook.delivery.attempts")
                .description("Attempts to deliver a webhook to a merchant")
                .tag("result", result)
                .register(registry)
                .increment();
    }
}
