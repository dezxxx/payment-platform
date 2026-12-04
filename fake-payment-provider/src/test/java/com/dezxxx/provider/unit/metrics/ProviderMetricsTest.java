package com.dezxxx.provider.unit.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.WebhookDirection;
import com.dezxxx.provider.entity.WebhookEventType;
import com.dezxxx.provider.metrics.ProviderMetrics;
import com.dezxxx.provider.repository.WebhookRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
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
@DisplayName("ProviderMetrics: finished operations after commit, delivery attempts, oldest undelivered webhook")
class ProviderMetricsTest {

    @Mock
    private WebhookRepository webhookRepository;

    private SimpleMeterRegistry registry;

    private ProviderMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new ProviderMetrics(registry, webhookRepository);
    }

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("given an open DB transaction, when an operation finishes, then the counter waits for the commit and counts once after it")
    void countsFinishedOperationAfterCommit() {
        // given
        TransactionSynchronizationManager.initSynchronization();

        // when
        metrics.operationFinishedAfterCommit(WebhookEventType.TRANSACTION, OperationStatus.SUCCESS);

        // then
        assertThat(finishedCount("TRANSACTION", "SUCCESS")).isZero();
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        assertThat(finishedCount("TRANSACTION", "SUCCESS")).isEqualTo(1);
    }

    @Test
    @DisplayName("given a DB transaction rolled back, when an operation finished in it, then nothing is counted")
    void skipsRolledBackOperation() {
        // given
        TransactionSynchronizationManager.initSynchronization();

        // when
        metrics.operationFinishedAfterCommit(WebhookEventType.PAYOUT, OperationStatus.FAILED);
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        // then
        assertThat(finishedCount("PAYOUT", "FAILED")).isZero();
    }

    @Test
    @DisplayName("given delivered and failed attempts, when counting, then each result has its own counter")
    void countsDeliveryAttemptsByResult() {
        // when
        metrics.webhookDelivered();
        metrics.webhookDeliveryFailed();
        metrics.webhookDeliveryFailed();

        // then
        assertThat(registry.get("provider.webhook.delivery.attempts").tag("result", "delivered").counter().count())
                .isEqualTo(1);
        assertThat(registry.get("provider.webhook.delivery.attempts").tag("result", "failed").counter().count())
                .isEqualTo(2);
    }

    @Test
    @DisplayName("given the oldest undelivered webhook created 90 s ago, when refreshing, then the gauge shows about 90; with none, 0")
    void showsAgeOfOldestUndelivered() {
        // given
        when(webhookRepository.findOldestUndeliveredCreatedAt(WebhookDirection.OUTBOUND))
                .thenReturn(Optional.of(Instant.now().minusSeconds(90)))
                .thenReturn(Optional.empty());

        // when
        metrics.refreshOldestUndelivered();

        // then
        assertThat(oldestUndeliveredSeconds()).isBetween(89.0, 91.0);

        // when
        metrics.refreshOldestUndelivered();

        // then
        assertThat(oldestUndeliveredSeconds()).isZero();
    }

    private double finishedCount(String type, String status) {
        Counter counter = registry.find("provider.operations.finished").tags("type", type, "status", status).counter();
        return counter == null ? 0 : counter.count();
    }

    private double oldestUndeliveredSeconds() {
        return registry.get("provider.webhook.undelivered.oldest").gauge().value();
    }
}
