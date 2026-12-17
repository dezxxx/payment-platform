package com.dezxxx.webhook.unit.kafka;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.webhook.config.KafkaConfig;
import com.dezxxx.webhook.config.OutboxProperties;
import com.dezxxx.webhook.entity.OutboxEvent;
import com.dezxxx.webhook.kafka.OutboxEventPublisher;
import com.dezxxx.webhook.repository.OutboxEventRepository;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
@DisplayName("One run of the outbox publisher")
class OutboxEventPublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private KafkaTemplate<Object, Object> kafkaTemplate;

    @Mock
    private TransactionTemplate transactionTemplate;

    private OutboxEventPublisher publisher;

    // KafkaConfig's static block lets Avro build the event classes, as it does on startup
    @BeforeAll
    static void trustEventClasses() throws ClassNotFoundException {
        Class.forName(KafkaConfig.class.getName());
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        publisher = new OutboxEventPublisher(outboxEventRepository, kafkaTemplate,
                new OutboxProperties(Duration.ofSeconds(1), 100, Duration.ofSeconds(1)), transactionTemplate,
                Tracer.NOOP, Propagator.NOOP, Clock.fixed(NOW, ZoneOffset.UTC));
        doAnswer(invocation -> {
            invocation.<Consumer<TransactionStatus>>getArgument(0).accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any(Consumer.class));
    }

    @Test
    @DisplayName("Events confirmed by Kafka are marked as sent")
    void marksAcknowledgedRowsSent() throws Exception {
        // given
        OutboxEvent first = row();
        OutboxEvent second = row();
        when(outboxEventRepository.lockUnsent(100)).thenReturn(List.of(first, second));
        when(kafkaTemplate.send(eq("payment.status.updated"), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(new SendResult<>(null, null)));

        // when
        publisher.publishUnsentEvents();

        // then
        verify(kafkaTemplate).send(eq("payment.status.updated"), eq(first.getEventKey()), any(PaymentStatusUpdated.class));
        verify(outboxEventRepository).markSent(first.getUid(), NOW);
        verify(outboxEventRepository).markSent(second.getUid(), NOW);
    }

    @Test
    @DisplayName("When Kafka does not confirm an event, the next ones are not sent")
    void stopsBatchOnFirstFailure() {
        // given
        OutboxEvent first = row();
        OutboxEvent second = row();
        when(outboxEventRepository.lockUnsent(100)).thenReturn(List.of(first, second));
        when(kafkaTemplate.send(eq("payment.status.updated"), eq(first.getEventKey()), any()))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("no broker")));

        // when
        publisher.publishUnsentEvents();

        // then
        verify(outboxEventRepository, never()).markSent(any(), any());
        verify(outboxEventRepository, never()).markFailed(any(), any(), any());
        verify(kafkaTemplate, never()).send(any(), eq(second.getEventKey()), any());
    }

    @Test
    @DisplayName("A broken event is set aside, the next one is sent")
    void setsUndecodableRowAside() {
        // given
        OutboxEvent broken = row();
        broken.setPayload(new byte[] {1, 2, 3});
        OutboxEvent second = row();
        when(outboxEventRepository.lockUnsent(100)).thenReturn(List.of(broken, second));
        when(kafkaTemplate.send(eq("payment.status.updated"), eq(second.getEventKey()), any()))
                .thenReturn(CompletableFuture.completedFuture(new SendResult<>(null, null)));

        // when
        publisher.publishUnsentEvents();

        // then
        verify(outboxEventRepository).markFailed(eq(broken.getUid()), eq(NOW), anyString());
        verify(outboxEventRepository, never()).markSent(eq(broken.getUid()), any());
        verify(outboxEventRepository).markSent(second.getUid(), NOW);
    }

    private static OutboxEvent row() {
        UUID transactionUid = UUID.randomUUID();
        PaymentStatusUpdated event = PaymentStatusUpdated.newBuilder()
                .setEventId(UUID.randomUUID())
                .setTransactionUid(transactionUid)
                .setExternalId(UUID.randomUUID())
                .setStatus(PaymentOutcome.SUCCESS)
                .setReason(null)
                .setOccurredAt(NOW)
                .build();
        OutboxEvent row = new OutboxEvent();
        row.setUid(UUID.randomUUID());
        row.setTopic("payment.status.updated");
        row.setEventKey(transactionUid.toString());
        row.setPayload(bytes(event));
        return row;
    }

    private static byte[] bytes(PaymentStatusUpdated event) {
        try {
            ByteBuffer buffer = event.toByteBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
