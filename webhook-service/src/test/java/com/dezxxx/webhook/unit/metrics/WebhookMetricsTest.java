package com.dezxxx.webhook.unit.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.config.WebhookReceiverProperties.ProviderSettings;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.OutboxEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.unit.DataSize;

@ExtendWith(MockitoExtension.class)
@DisplayName("Metrics of webhook-service")
class WebhookMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Mock
    private OutboxEventRepository outboxEventRepository;

    private WebhookMetrics metrics;

    @BeforeEach
    void setUp() {
        metrics = new WebhookMetrics(registry, outboxEventRepository,
                new WebhookReceiverProperties(DataSize.ofKilobytes(64), Duration.ofMinutes(5),
                        Map.of("fake-payment-provider", new ProviderSettings("secret"))));
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    @DisplayName("When the service starts, the alert counters are 0")
    void alertCountersStartAtZero() {
        // then
        assertThat(registry.get("webhook.received").tag("provider", "fake-payment-provider")
                .tag("result", WebhookMetrics.RESULT_UNKNOWN).counter().count()).isZero();
        assertThat(registry.get("webhook.rejected").tag("provider", "fake-payment-provider")
                .tag("cause", WebhookMetrics.CAUSE_SIGNATURE).counter().count()).isZero();
        assertThat(registry.get("webhook.rejected").tag("provider", "fake-payment-provider")
                .tag("cause", WebhookMetrics.CAUSE_TIMESTAMP).counter().count()).isZero();
    }

    @Test
    @DisplayName("When a notification is saved, it is added to the counter only after the commit")
    void countsReceivedAfterCommit() {
        // when
        metrics.receivedAfterCommit("fake-payment-provider", WebhookMetrics.RESULT_ACCEPTED);

        // then
        assertThat(registry.find("webhook.received").tag("result", WebhookMetrics.RESULT_ACCEPTED).counter()).isNull();

        // when
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        // then
        assertThat(registry.get("webhook.received").tag("provider", "fake-payment-provider")
                .tag("result", WebhookMetrics.RESULT_ACCEPTED).counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("When a request is rejected, its cause is added to the counter")
    void countsRejections() {
        // when
        metrics.rejected("fake-payment-provider", WebhookMetrics.CAUSE_SIGNATURE);
        metrics.rejected("fake-payment-provider", WebhookMetrics.CAUSE_TIMESTAMP);

        // then
        assertThat(registry.get("webhook.rejected").tag("cause", WebhookMetrics.CAUSE_SIGNATURE).counter().count())
                .isEqualTo(1);
        assertThat(registry.get("webhook.rejected").tag("cause", WebhookMetrics.CAUSE_TIMESTAMP).counter().count())
                .isEqualTo(1);
        assertThat(registry.get("webhook.received").tag("provider", "fake-payment-provider")
                .tag("result", WebhookMetrics.RESULT_REJECTED).counter().count()).isEqualTo(2);
    }

    @Test
    @DisplayName("When events wait in the outbox, the metrics show how many are unsent and how many are set aside")
    void readsUnsentAndFailedRows() {
        // given
        when(outboxEventRepository.countUnsent()).thenReturn(3L);
        when(outboxEventRepository.countFailed()).thenReturn(1L);

        // when, then
        assertThat(registry.get("outbox.unsent").gauge().value()).isEqualTo(3);
        assertThat(registry.get("outbox.failed").gauge().value()).isEqualTo(1);
    }
}
