package com.dezxxx.transaction.unit.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.metrics.TransactionMetrics;
import com.dezxxx.transaction.repository.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
@DisplayName("TransactionMetrics")
class TransactionMetricsTest {

    @Mock
    private TransactionRepository transactionRepository;

    private MeterRegistry registry;

    private TransactionMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new TransactionMetrics(registry, transactionRepository);
    }

    @Test
    @DisplayName("given PENDING transactions, when refreshed, then the gauges show counts and ages in whole seconds")
    void refreshesGauges() {
        // given
        when(transactionRepository.countPending()).thenReturn(5L);
        when(transactionRepository.findOldestPendingAgeSeconds()).thenReturn(Optional.of(600.6));

        // when
        metrics.refresh();

        // then
        assertThat(gauge("transaction.pending")).isEqualTo(5);
        assertThat(gauge("transaction.pending.oldest")).isEqualTo(601);
    }

    @Test
    @DisplayName("given nothing waits, when refreshed, then every gauge is 0")
    void zeroWhenNothingWaits() {
        // given
        when(transactionRepository.findOldestPendingAgeSeconds()).thenReturn(Optional.empty());

        // when
        metrics.refresh();

        // then
        assertThat(gauge("transaction.pending")).isZero();
        assertThat(gauge("transaction.pending.oldest")).isZero();
    }

    @Test
    @DisplayName("given nothing counted yet, when the service has just started, then the counters of the alerts are there with 0")
    void alertCountersStartAtZero() {
        // then
        assertThat(deadLetters("payment.status.updated")).isZero();
        for (String type : List.of("DEPOSIT", "WITHDRAWAL")) {
            assertThat(registry.get("transaction.inconsistent").tag("type", type).counter().count()).isZero();
            assertThat(registry.get("transaction.provider.payment.mismatch").tag("type", type).counter().count())
                    .isZero();
        }
    }

    @Test
    @DisplayName("given dead letters from two topics, when counted, then one series per topic")
    void countsDeadLettersPerTopic() {
        // when
        metrics.deadLettered("deposit-completed");
        metrics.deadLettered("deposit-completed");
        metrics.deadLettered("withdrawal-failed");

        // then
        assertThat(deadLetters("deposit-completed")).isEqualTo(2);
        assertThat(deadLetters("withdrawal-failed")).isEqualTo(1);
    }

    @Test
    @DisplayName("given two withdrawals paid out after their cancel, when counted, then 2 in the WITHDRAWAL series")
    void countsInconsistentPerType() {
        // when
        metrics.inconsistent(TransactionPaymentType.WITHDRAWAL);
        metrics.inconsistent(TransactionPaymentType.WITHDRAWAL);

        // then
        assertThat(registry.get("transaction.inconsistent").tag("type", "WITHDRAWAL").counter().count())
                .isEqualTo(2);
    }

    @Test
    @DisplayName("given a finished deposit and a failed withdrawal, when their transactions commit,"
            + " then one count per type and status")
    void countsFinishedAfterCommit() {
        // given
        TransactionSynchronizationManager.initSynchronization();
        metrics.finishedAfterCommit(TransactionPaymentType.DEPOSIT, TransactionStatus.COMPLETED);
        metrics.finishedAfterCommit(TransactionPaymentType.WITHDRAWAL, TransactionStatus.FAILED);

        // when
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        // then
        assertThat(finished("DEPOSIT", "COMPLETED")).isEqualTo(1);
        assertThat(finished("WITHDRAWAL", "FAILED")).isEqualTo(1);
    }

    @Test
    @DisplayName("given a finished deposit, when its transaction rolls back, then nothing is counted")
    void rollbackIsNotCounted() {
        // given
        TransactionSynchronizationManager.initSynchronization();
        metrics.finishedAfterCommit(TransactionPaymentType.DEPOSIT, TransactionStatus.COMPLETED);

        // when
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        // then
        assertThat(registry.find("transaction.finished").counter()).isNull();
    }

    @Test
    @DisplayName("given counts of two shards, when the publisher reports them, then transaction.outbox.unsent and transaction.outbox.failed per shard hold the latest")
    void keepsOutboxCountsPerShard() {
        // when
        metrics.outboxUnsent("ds_0", 3);
        metrics.outboxUnsent("ds_1", 0);
        metrics.outboxUnsent("ds_0", 1);
        metrics.outboxFailed("ds_0", 0);
        metrics.outboxFailed("ds_0", 2);

        // then
        assertThat(registry.get("transaction.outbox.unsent").tag("shard", "ds_0").gauge().value()).isEqualTo(1);
        assertThat(registry.get("transaction.outbox.unsent").tag("shard", "ds_1").gauge().value()).isZero();
        assertThat(registry.get("transaction.outbox.failed").tag("shard", "ds_0").gauge().value()).isEqualTo(2);
    }

    @Test
    @DisplayName("given another provider id reported, when counting, then transaction.provider.payment.mismatch by type")
    void countsProviderPaymentMismatch() {
        // when
        metrics.providerPaymentMismatch(TransactionPaymentType.WITHDRAWAL);

        // then
        assertThat(registry.get("transaction.provider.payment.mismatch").tag("type", "WITHDRAWAL").counter().count())
                .isEqualTo(1);
    }

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private double finished(String type, String status) {
        return registry.get("transaction.finished").tag("type", type).tag("status", status).counter().count();
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    private double deadLetters(String topic) {
        return registry.get("transaction.events.dead.letter").tag("topic", topic).counter().count();
    }
}
