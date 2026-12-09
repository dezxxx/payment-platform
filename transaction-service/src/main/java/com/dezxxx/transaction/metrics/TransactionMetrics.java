package com.dezxxx.transaction.metrics;

import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.repository.TransactionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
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
    }

    @Scheduled(fixedDelayString = "${transaction.metrics.refresh-interval}")
    public void refresh() {
        pendingTransactions.set(transactionRepository.countPending());
        oldestPendingSeconds.set(seconds(transactionRepository.findOldestPendingAgeSeconds()));
    }

    // the payment ended opposite to the transaction (a SUCCESS after the cancel): ERROR in the log, an alert here
    public void inconsistent(TransactionPaymentType type) {
        Counter.builder("transaction.inconsistent")
                .description("Payment outcomes opposite to the finished transaction; support settles each")
                .tag("type", type.name())
                .register(registry)
                .increment();
    }

    public void deadLettered(String topic) {
        Counter.builder("transaction.events.dead.letter")
                .description("Messages the consumer gave up on and published to its dead letter topic")
                .tag("topic", topic)
                .register(registry)
                .increment();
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

    private static long seconds(Optional<Double> age) {
        return age.map(Math::round).orElse(0L);
    }
}
