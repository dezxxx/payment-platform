package com.dezxxx.webhook.unit.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.OutcomeNotPublishedException;
import com.dezxxx.webhook.kafka.OutcomeKafkaProducer;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.ProviderWebhookRepository;
import java.util.UUID;
import org.apache.avro.specific.SpecificRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("FakePaymentProviderAdapter: the notification is written to provider_webhooks, then published to Kafka")
class FakePaymentProviderAdapterTest {

    private static final UUID PAYMENT_KEY = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");
    private static final UUID PROVIDER_OPERATION_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d92");
    private static final long WEBHOOK_ID = 7L;

    @Mock
    private OutcomeKafkaProducer outcomeKafkaProducer;

    @Mock
    private ProviderWebhookRepository providerWebhookRepository;

    @Mock
    private WebhookMetrics metrics;

    private FakePaymentProviderAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new FakePaymentProviderAdapter(new FakePaymentProviderMapper(), outcomeKafkaProducer,
                providerWebhookRepository, metrics);
    }

    @Test
    @DisplayName("given a deposit SUCCESS, when publishing it, then the row is written first, then PaymentStatusUpdated SUCCESS keyed by the paymentKey, counted")
    void depositSuccessIsRecordedThenPublished() {
        // given
        StatusUpdateDto update = notification(StatusUpdateDto.StatusEnum.SUCCESS, null);

        // when
        adapter.publishTransactionOutcome(WEBHOOK_ID, update);

        // then
        InOrder order = inOrder(providerWebhookRepository, outcomeKafkaProducer);
        order.verify(providerWebhookRepository).recordParsed(WEBHOOK_ID, PAYMENT_KEY, PROVIDER_OPERATION_ID, "SUCCESS");
        order.verify(outcomeKafkaProducer).sendAndAwaitAck(eq(EventTopics.PAYMENT_STATUS_UPDATED), eq(PAYMENT_KEY),
                any(SpecificRecord.class));
        PaymentStatusUpdated event = published();
        assertThat(event.getPaymentKey()).isEqualTo(PAYMENT_KEY);
        assertThat(event.getStatus()).isEqualTo(PaymentOutcome.SUCCESS);
        verify(metrics).published(WebhookMetrics.DEPOSIT, "SUCCESS");
    }

    @Test
    @DisplayName("given a payout FAILED with a reason, when publishing it, then PaymentStatusUpdated FAILED with the reason, counted as withdrawal")
    void payoutFailureKeepsItsReason() {
        // given
        StatusUpdateDto update = notification(StatusUpdateDto.StatusEnum.FAILED, "ACCOUNT_CLOSED");

        // when
        adapter.publishPayoutOutcome(WEBHOOK_ID, update);

        // then
        PaymentStatusUpdated event = published();
        assertThat(event.getStatus()).isEqualTo(PaymentOutcome.FAILED);
        assertThat(event.getReason()).isEqualTo("ACCOUNT_CLOSED");
        verify(metrics).published(WebhookMetrics.WITHDRAWAL, "FAILED");
    }

    @Test
    @DisplayName("given Kafka does not confirm, when publishing, then OutcomeNotPublishedException goes up for the 503, the row stays and the failure is counted")
    void kafkaFailureIsCountedAndThrown() {
        // given
        StatusUpdateDto update = notification(StatusUpdateDto.StatusEnum.SUCCESS, null);
        OutcomeNotPublishedException notPublished = new OutcomeNotPublishedException(
                EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY, new IllegalStateException("broker down"));
        doThrow(notPublished).when(outcomeKafkaProducer)
                .sendAndAwaitAck(eq(EventTopics.PAYMENT_STATUS_UPDATED), eq(PAYMENT_KEY), any(SpecificRecord.class));

        // when, then
        assertThatThrownBy(() -> adapter.publishTransactionOutcome(WEBHOOK_ID, update)).isSameAs(notPublished);
        verify(providerWebhookRepository).recordParsed(WEBHOOK_ID, PAYMENT_KEY, PROVIDER_OPERATION_ID, "SUCCESS");
        verify(metrics).notPublished(WebhookMetrics.DEPOSIT);
        verify(metrics, never()).published(any(), any());
    }

    private PaymentStatusUpdated published() {
        ArgumentCaptor<SpecificRecord> event = ArgumentCaptor.forClass(SpecificRecord.class);
        verify(outcomeKafkaProducer).sendAndAwaitAck(eq(EventTopics.PAYMENT_STATUS_UPDATED), eq(PAYMENT_KEY),
                event.capture());
        return (PaymentStatusUpdated) event.getValue();
    }

    private static StatusUpdateDto notification(StatusUpdateDto.StatusEnum status, String reason) {
        return new StatusUpdateDto(PROVIDER_OPERATION_ID, status)
                .externalId(PAYMENT_KEY.toString())
                .reason(reason);
    }
}
