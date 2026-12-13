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
@DisplayName("WebhookMetrics: the names the dashboard and the alerts read")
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
    @DisplayName("given a configured provider, when the service has just started, then the counters of the alerts are there with 0")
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
    @DisplayName("given an accepted notification, when the transaction commits, then webhook.received{provider,result} counts it; before the commit nothing")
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
    @DisplayName("given two refused notifications, when counting, then webhook.rejected by provider and cause")
    void countsRejections() {
        // when
        metrics.rejected("fake-payment-provider", WebhookMetrics.CAUSE_SIGNATURE);
        metrics.rejected("fake-payment-provider", WebhookMetrics.CAUSE_TIMESTAMP);

        // then
        assertThat(registry.get("webhook.rejected").tag("cause", WebhookMetrics.CAUSE_SIGNATURE).counter().count())
                .isEqualTo(1);
        assertThat(registry.get("webhook.rejected").tag("cause", WebhookMetrics.CAUSE_TIMESTAMP).counter().count())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("given 3 unsent rows, when the gauge is read, then outbox.unsent is 3")
    void readsUnsentRows() {
        // given
        when(outboxEventRepository.countUnsent()).thenReturn(3L);

        // when, then
        assertThat(registry.get("outbox.unsent").gauge().value()).isEqualTo(3);
    }
}
