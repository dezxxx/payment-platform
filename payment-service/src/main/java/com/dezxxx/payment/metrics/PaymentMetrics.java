package com.dezxxx.payment.metrics;

import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.entity.PaymentStatus;
import com.dezxxx.payment.entity.PaymentType;
import com.dezxxx.payment.provider.ProviderResult;
import com.dezxxx.payment.repository.PaymentRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class PaymentMetrics {

    private final MeterRegistry registry;
    private final PaymentRepository paymentRepository;
    private final PaymentProperties properties;

    // refreshStaleNew() fills it, a scrape only reads it
    private final AtomicLong staleNewPayments = new AtomicLong();

    private final Counter providerRetries;

    public PaymentMetrics(MeterRegistry registry, PaymentRepository paymentRepository, PaymentProperties properties) {
        this.registry = registry;
        this.paymentRepository = paymentRepository;
        this.properties = properties;
        Gauge.builder("payment.new.stale", staleNewPayments, AtomicLong::get)
                .description("Payments still NEW after the threshold: the service died before the provider's answer")
                .register(registry);
        this.providerRetries = Counter.builder("payment.provider.retry")
                .description("Repeated calls to the provider after a call without a result")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${payment.metrics.refresh-interval}")
    public void refreshStaleNew() {
        Instant createdBefore = Instant.now().minus(properties.metrics().newStaleAfter());
        staleNewPayments.set(paymentRepository.countNewCreatedBefore(createdBefore));
    }

    public void providerRetried() {
        providerRetries.increment();
    }

    public void created(PaymentType type, ProviderResult.Outcome outcome) {
        Counter.builder("payment.created")
                .description("Finished calls to the provider by their outcome")
                .tag("type", type.name())
                .tag("result", outcome.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
    }

    public void deadLettered(String topic) {
        Counter.builder("payment.events.dead.letter")
                .description("Outcome events the consumer gave up on and published to its dead letter topic")
                .tag("topic", topic)
                .register(registry)
                .increment();
    }

    // counted only when the database has kept the change: a rolled back transaction is not counted
    public void finishedAfterCommit(PaymentType type, PaymentStatus status) {
        afterCommit(() -> Counter.builder("payment.finished")
                .description("Payments that got their outcome from the event, once per payment")
                .tag("type", type.name())
                .tag("status", status.name())
                .register(registry)
                .increment());
    }

    public void inconsistentAfterCommit() {
        afterCommit(() -> Counter.builder("payment.inconsistent")
                .description("Outcome events opposite to the payment's final status")
                .register(registry)
                .increment());
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
