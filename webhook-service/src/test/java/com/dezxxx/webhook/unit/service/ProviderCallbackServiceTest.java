package com.dezxxx.webhook.unit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.webhook.config.KafkaConfig;
import com.dezxxx.webhook.entity.OutboxEvent;
import com.dezxxx.webhook.entity.ProviderCallback;
import com.dezxxx.webhook.entity.UnknownCallback;
import com.dezxxx.webhook.entity.UnknownCallbackCause;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.OutboxEventRepository;
import com.dezxxx.webhook.repository.ProviderCallbackRepository;
import com.dezxxx.webhook.repository.UnknownCallbackRepository;
import com.dezxxx.webhook.service.ProviderCallbackService;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("Saving a notification")
class ProviderCallbackServiceTest {

    private static final UUID TRANSACTION_UID = UUID.fromString("5b1f8a52-1f3c-4c5d-9a0e-6f7b8c9d0e1f");

    private static final UUID EXTERNAL_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d90");

    private static final byte[] BODY = "{\"eventId\":\"e\"}".getBytes(StandardCharsets.UTF_8);

    @Mock
    private ProviderCallbackRepository providerCallbackRepository;

    @Mock
    private UnknownCallbackRepository unknownCallbackRepository;

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private WebhookMetrics metrics;

    private ProviderCallbackService service;

    // KafkaConfig's static block lets Avro build the event classes, as it does on startup
    @BeforeAll
    static void trustEventClasses() throws ClassNotFoundException {
        Class.forName(KafkaConfig.class.getName());
    }

    @BeforeEach
    void setUp() {
        service = new ProviderCallbackService(providerCallbackRepository, unknownCallbackRepository,
                outboxEventRepository, metrics, Tracer.NOOP, Propagator.NOOP);
    }

    @Test
    @DisplayName("A new notification is saved and its event is put into the outbox")
    void queuesEventForNewNotification() throws Exception {
        // given
        ProviderCallback callback = callback();
        when(providerCallbackRepository.insertIfNewEvent(callback)).thenReturn(1);

        // when
        service.saveCallback(callback, BODY);

        // then
        assertThat(callback.getPayload()).isEqualTo("{\"eventId\":\"e\"}");
        ArgumentCaptor<OutboxEvent> row = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository).save(row.capture());
        assertThat(row.getValue().getTopic()).isEqualTo("payment.status.updated");
        assertThat(row.getValue().getEventKey()).isEqualTo(TRANSACTION_UID.toString());
        PaymentStatusUpdated event = PaymentStatusUpdated.fromByteBuffer(ByteBuffer.wrap(row.getValue().getPayload()));
        assertThat(event.getTransactionUid()).isEqualTo(TRANSACTION_UID);
        assertThat(event.getExternalId()).isEqualTo(EXTERNAL_ID);
        assertThat(event.getStatus()).isEqualTo(PaymentOutcome.FAILED);
        assertThat(event.getReason()).hasToString("Card declined");
        assertThat(event.getOccurredAt()).isEqualTo(Instant.parse("2026-12-11T10:00:00Z"));
        assertThat(event.getEventId()).isNotNull().isEqualTo(row.getValue().getUid());
        verify(metrics).receivedAfterCommit("fake-payment-provider", WebhookMetrics.RESULT_ACCEPTED);
    }

    @Test
    @DisplayName("A repeated notification puts no second event into the outbox")
    void writesNothingForRepeat() {
        // given
        ProviderCallback callback = callback();
        when(providerCallbackRepository.insertIfNewEvent(callback)).thenReturn(0);

        // when
        service.saveCallback(callback, BODY);

        // then
        verify(outboxEventRepository, never()).save(any());
        verify(metrics).receivedAfterCommit("fake-payment-provider", WebhookMetrics.RESULT_DUPLICATE);
    }

    @Test
    @DisplayName("A notification that was not understood is kept with its cause")
    void keepsUnknownCallback() {
        // given
        byte[] body = "{\"a\":\"x\u0000\"".getBytes(StandardCharsets.UTF_8);
        when(unknownCallbackRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        // when
        service.saveUnknownCallback("fake-payment-provider", UnknownCallbackCause.MALFORMED_JSON, "Unexpected end-of-input",
                body);

        // then
        ArgumentCaptor<UnknownCallback> saved = ArgumentCaptor.forClass(UnknownCallback.class);
        verify(unknownCallbackRepository).save(saved.capture());
        assertThat(saved.getValue().getProvider()).isEqualTo("fake-payment-provider");
        assertThat(saved.getValue().getCause()).isEqualTo(UnknownCallbackCause.MALFORMED_JSON);
        assertThat(saved.getValue().getPayload()).doesNotContain("\u0000").contains("x�");
        verify(outboxEventRepository, never()).save(any());
        verify(metrics).receivedAfterCommit("fake-payment-provider", WebhookMetrics.RESULT_UNKNOWN);
    }

    private static ProviderCallback callback() {
        ProviderCallback callback = new ProviderCallback();
        callback.setProvider("fake-payment-provider");
        callback.setProviderEventId(UUID.randomUUID());
        callback.setType("PAYMENT");
        callback.setExternalId(EXTERNAL_ID);
        callback.setTransactionUid(TRANSACTION_UID);
        callback.setStatus("FAILED");
        callback.setReason("Card declined");
        callback.setOccurredAt(Instant.parse("2026-12-11T10:00:00Z"));
        return callback;
    }
}
