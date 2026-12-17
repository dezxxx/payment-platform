package com.dezxxx.transaction.metrics;

import com.dezxxx.event.EventTopics;
import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.repository.TransactionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class TransactionMetrics {

    private static final String SECONDS = "seconds";

    private final MeterRegistry registry;
    private final TransactionRepository transactionRepository;

    // refresh() fills them, a scrape only reads them
    private final AtomicLong pendingTransactions = new AtomicLong();
    private final AtomicLong oldestPendingSeconds = new AtomicLong();
    private final Map<String, AtomicLong> outboxUnsentByShard = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> outboxFailedByShard = new ConcurrentHashMap<>();

    public TransactionMetrics(MeterRegistry registry, TransactionRepository transactionRepository) {
        this.registry = registry;
        this.transactionRepository = transactionRepository;
        Gauge.builder("transaction.pending", pendingTransactions, AtomicLong::get)
                .description("Transactions waiting for the payment outcome")
                .register(registry);
        Gauge.builder("transaction.pending.oldest", oldestPendingSeconds, AtomicLong::get)
                .description("How long the oldest PENDING transaction has been waiting, 0 when there is none")
                .baseUnit(SECONDS)
                .register(registry);
        registerAlertCounters();
    }

    @Scheduled(fixedDelayString = "${transaction.metrics.refresh-interval}")
    public void refresh() {
        pendingTransactions.set(transactionRepository.countPending());
        oldestPendingSeconds.set(seconds(transactionRepository.findOldestPendingAgeSeconds()));
    }

    // the payment ended opposite to the transaction (a SUCCESS after the cancel): ERROR in the log, an alert here
    public void inconsistent(TransactionPaymentType type) {
        inconsistentCounter(type).increment();
    }

    // the provider's id kept with the transaction differs from the one now reported: support compares both
    public void providerPaymentMismatch(TransactionPaymentType type) {
        providerPaymentMismatchCounter(type).increment();
    }

    // TransactionStatusPublisher counts each shard after its batch; a scrape only reads the number
    public void outboxUnsent(String shard, long unsent) {
        outboxUnsentByShard.computeIfAbsent(shard, name -> shardGauge("transaction.outbox.unsent", name,
                "Events in outbox_events of the shard not yet confirmed by Kafka")).set(unsent);
    }

    // the events support has to look at: the publisher cannot read their rows
    public void outboxFailed(String shard, long failed) {
        outboxFailedByShard.computeIfAbsent(shard, name -> shardGauge("transaction.outbox.failed", name,
                "Events in outbox_events of the shard set aside: their row cannot be read")).set(failed);
    }

    public void deadLettered(String topic) {
        deadLetterCounter(topic).increment();
    }

    // counted only when the database has kept the new status: a rolled back transaction is not counted
    public void finishedAfterCommit(TransactionPaymentType type, TransactionStatus status) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Counter.builder("transaction.finished")
                        .description("Transactions that reached their final status, once per transaction")
                        .tag("type", type.name())
                        .tag("status", status.name())
                        .register(registry)
                        .increment();
            }
        });
    }

    // increase() in an alert does not see a counter that appears with 1 already in it;
    // a transfer has no provider, so it has neither of the two counters
    private void registerAlertCounters() {
        for (TransactionPaymentType type : List.of(TransactionPaymentType.DEPOSIT, TransactionPaymentType.WITHDRAWAL)) {
            inconsistentCounter(type);
            providerPaymentMismatchCounter(type);
        }
        deadLetterCounter(EventTopics.PAYMENT_STATUS_UPDATED);
    }

    private AtomicLong shardGauge(String meter, String shard, String description) {
        AtomicLong value = new AtomicLong();
        Gauge.builder(meter, value, AtomicLong::get)
                .description(description)
                .tag("shard", shard)
                .register(registry);
        return value;
    }

    private Counter inconsistentCounter(TransactionPaymentType type) {
        return Counter.builder("transaction.inconsistent")
                .description("Payment outcomes opposite to the finished transaction; support settles each")
                .tag("type", type.name())
                .register(registry);
    }

    private Counter providerPaymentMismatchCounter(TransactionPaymentType type) {
        return Counter.builder("transaction.provider.payment.mismatch")
                .description("Another provider id reported for a transaction that keeps one; nothing changes")
                .tag("type", type.name())
                .register(registry);
    }

    private Counter deadLetterCounter(String topic) {
        return Counter.builder("transaction.events.dead.letter")
                .description("Messages the consumer gave up on and published to its dead letter topic")
                .tag("topic", topic)
                .register(registry);
    }

    private static long seconds(Optional<Double> age) {
        return age.map(Math::round).orElse(0L);
    }
}
