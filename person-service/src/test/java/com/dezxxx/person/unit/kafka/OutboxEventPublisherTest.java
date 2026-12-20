package com.dezxxx.person.unit.kafka;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dezxxx.event.UserRegistered;
import com.dezxxx.person.config.KafkaConfig;
import com.dezxxx.person.config.OutboxProperties;
import com.dezxxx.person.entity.OutboxEventEntity;
import com.dezxxx.person.kafka.OutboxEventPublisher;
import com.dezxxx.person.kafka.UserRegisteredPayload;
import com.dezxxx.person.repository.OutboxEventRepository;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.time.Duration;
import java.time.Instant;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("One run of the outbox publisher")
class OutboxEventPublisherTest {

    private static final String TOPIC = "user.registered";

    private static final String EMAIL = "ivan.petrov@example.org";

    private static final Instant REGISTERED_AT = Instant.parse("2026-12-17T10:00:00Z");

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private KafkaTemplate<Object, Object> kafkaTemplate;

    @Mock
    private TransactionTemplate transactionTemplate;

    private OutboxEventPublisher publisher;

    @BeforeAll
    static void trustEventClasses() throws ClassNotFoundException {
        Class.forName(KafkaConfig.class.getName());
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        publisher = new OutboxEventPublisher(outboxEventRepository, kafkaTemplate,
                new OutboxProperties(Duration.ofSeconds(1), 100, Duration.ofSeconds(1)), transactionTemplate,
                objectMapper, Tracer.NOOP, Propagator.NOOP);
        doAnswer(invocation -> {
            invocation.<Consumer<TransactionStatus>>getArgument(0).accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any(Consumer.class));
    }

    @Test
    @DisplayName("An event confirmed by Kafka is marked as sent and carries the id of its row")
    void marksAcknowledgedEventSent() {
        // given
        OutboxEventEntity event = event();
        when(outboxEventRepository.lockUnsent(100)).thenReturn(List.of(event));
        givenKafkaTakes(event);

        // when
        publisher.publishUnsentEvents();

        // then
        verify(kafkaTemplate).send(TOPIC, keyOf(event),
                new UserRegistered(event.getUid(), event.getUserUid(), EMAIL, REGISTERED_AT));
        verify(outboxEventRepository).markSent(eq(event.getUid()), any());
    }

    @Test
    @DisplayName("When Kafka does not confirm an event, it stays unsent and the next ones wait")
    void stopsBatchOnFirstFailure() {
        // given
        OutboxEventEntity first = event();
        OutboxEventEntity second = event();
        when(outboxEventRepository.lockUnsent(100)).thenReturn(List.of(first, second));
        when(kafkaTemplate.send(eq(TOPIC), eq(keyOf(first)), any()))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("no broker")));

        // when
        publisher.publishUnsentEvents();

        // then
        verify(outboxEventRepository, never()).markSent(any(), any());
        verify(outboxEventRepository, never()).markFailed(any(), any(), any());
        verify(kafkaTemplate, never()).send(any(), eq(keyOf(second)), any());
    }

    @Test
    @DisplayName("An event that cannot be read is set aside and does not block the next one")
    void setsUnreadableEventAside() {
        // given
        OutboxEventEntity unreadable = event();
        unreadable.setPayload("{\"userUid\": 5}");
        OutboxEventEntity withoutEmail = event();
        withoutEmail.setPayload(payload(withoutEmail.getUserUid(), null));
        OutboxEventEntity next = event();
        when(outboxEventRepository.lockUnsent(100)).thenReturn(List.of(unreadable, withoutEmail, next));
        givenKafkaTakes(next);

        // when
        publisher.publishUnsentEvents();

        // then
        verify(outboxEventRepository).markFailed(eq(unreadable.getUid()), any(), anyString());
        verify(outboxEventRepository).markFailed(eq(withoutEmail.getUid()), any(), anyString());
        verify(outboxEventRepository).markSent(eq(next.getUid()), any());
    }

    private void givenKafkaTakes(OutboxEventEntity event) {
        when(kafkaTemplate.send(eq(TOPIC), eq(keyOf(event)), any()))
                .thenReturn(CompletableFuture.completedFuture(new SendResult<>(null, null)));
    }

    private OutboxEventEntity event() {
        OutboxEventEntity event = new OutboxEventEntity();
        event.setUid(UUID.randomUUID());
        event.setUserUid(UUID.randomUUID());
        event.setPayload(payload(event.getUserUid(), EMAIL));
        return event;
    }

    private String payload(UUID userUid, String email) {
        return objectMapper.writeValueAsString(new UserRegisteredPayload(userUid, email, REGISTERED_AT));
    }

    private static String keyOf(OutboxEventEntity event) {
        return event.getUserUid().toString();
    }
}
