package com.dezxxx.payment.metrics;

import com.dezxxx.event.EventTopics;
import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.entity.PaymentStatus;
import com.dezxxx.payment.entity.PaymentType;
import com.dezxxx.payment.provider.ProviderResult;
import com.dezxxx.payment.repository.PaymentRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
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
                .description("Payments still NEW after the first checks: the outcome at the provider is unknown")
                .register(registry);
        this.providerRetries = Counter.builder("payment.provider.retry")
                .description("Repeated calls to the provider after a call without a result")
                .register(registry);
        registerAlertCounters();
    }

    @Scheduled(fixedDelayString = "${payment.metrics.refresh-interval}")
    public void refreshStaleNew() {
        staleNewPayments.set(paymentRepository.countNewAfterChecks(properties.reconciliation().staleAfterChecks()));
    }

    public void providerRetried() {
        providerRetries.increment();
    }

    public void created(PaymentType type, ProviderResult.Outcome outcome) {
        Counter.builder("payment.provider.calls")
                .description("Finished calls to the provider by their outcome")
                .tag("type", type.name())
                .tag("result", outcome.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
    }

    public void reconciled(PaymentType type, ProviderResult.Outcome outcome) {
        reconcileCounter(type, outcome).increment();
    }

    public void deadLettered(String topic) {
        deadLetterCounter(topic).increment();
    }

    // counted only when the database has kept the change: a rolled back transaction is not counted
    public void finishedAfterCommit(PaymentType type, PaymentStatus status) {
        afterCommit(() -> finished(type, status));
    }

    public void finished(PaymentType type, PaymentStatus status) {
        Counter.builder("payment.finished")
                .description("Payments that got their outcome, once per payment")
                .tag("type", type.name())
                .tag("status", status.name())
                .register(registry)
                .increment();
    }

    public void inconsistentAfterCommit() {
        afterCommit(() -> inconsistentCounter().increment());
    }

    // increase() in an alert does not see a counter that appears with 1 already in it
    private void registerAlertCounters() {
        for (PaymentType type : PaymentType.values()) {
            reconcileCounter(type, ProviderResult.Outcome.REJECTED);
        }
        inconsistentCounter();
        deadLetterCounter(EventTopics.PAYMENT_STATUS_UPDATED);
    }

    private Counter reconcileCounter(PaymentType type, ProviderResult.Outcome outcome) {
        return Counter.builder("payment.reconcile")
                .description("Checks of payments with an unknown outcome, by the provider's answer")
                .tag("type", type.name())
                .tag("result", outcome.name().toLowerCase(Locale.ROOT))
                .register(registry);
    }

    private Counter inconsistentCounter() {
        return Counter.builder("payment.inconsistent")
                .description("Outcome events opposite to the payment's final status")
                .register(registry);
    }

    private Counter deadLetterCounter(String topic) {
        return Counter.builder("payment.events.dead.letter")
                .description("Outcome events the consumer gave up on and published to its dead letter topic")
                .tag("topic", topic)
                .register(registry);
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
