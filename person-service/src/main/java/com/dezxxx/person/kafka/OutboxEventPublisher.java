package com.dezxxx.person.kafka;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.UserRegistered;
import com.dezxxx.person.config.OutboxProperties;
import com.dezxxx.person.entity.OutboxEventEntity;
import com.dezxxx.person.repository.OutboxEventRepository;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.avro.AvroRuntimeException;
import org.apache.kafka.common.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventPublisher {

    private static final String TRACEPARENT = "traceparent";

    private static final int FAILURE_REASON_MAX_LENGTH = 255;

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<Object, Object> kafkaTemplate;
    private final OutboxProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final Tracer tracer;
    private final Propagator propagator;

    @Scheduled(fixedDelayString = "${person.outbox.publish-interval}")
    public void publishUnsentEvents() {
        transactionTemplate.executeWithoutResult(status -> publishBatch());
    }

    private void publishBatch() {
        for (OutboxEventEntity event : outboxEventRepository.lockUnsent(properties.batchSize())) {
            UserRegistered userRegistered;
            try {
                userRegistered = toUserRegistered(event);
            } catch (JacksonException | AvroRuntimeException ex) {
                setAside(event, ex);
                continue;
            }
            if (!send(event, userRegistered)) {
                return;
            }
        }
    }

    private UserRegistered toUserRegistered(OutboxEventEntity event) {
        UserRegisteredPayload payload = objectMapper.readValue(event.getPayload(), UserRegisteredPayload.class);
        return UserRegistered.newBuilder()
                .setEventId(event.getUid())
                .setUserUid(payload.userUid())
                .setEmail(payload.email())
                .setOccurredAt(payload.occurredAt())
                .build();
    }

    private void setAside(OutboxEventEntity event, RuntimeException ex) {
        String reason = ex.toString();
        outboxEventRepository.markFailed(event.getUid(), Instant.now(),
                reason.substring(0, Math.min(reason.length(), FAILURE_REASON_MAX_LENGTH)));
        log.error("Event {} of user_uid {} cannot be read, set aside in outbox_events", event.getUid(),
                event.getUserUid(), ex);
    }

    @SuppressWarnings("try")
    private boolean send(OutboxEventEntity event, UserRegistered userRegistered) {
        Span span = continueTrace(event.getTraceparent()).name("publish " + EventTopics.USER_REGISTERED).start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            kafkaTemplate.send(EventTopics.USER_REGISTERED, event.getUserUid().toString(), userRegistered)
                    .get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            outboxEventRepository.markSent(event.getUid(), Instant.now());
            log.info("Event {} of user_uid {} sent to {}", event.getUid(), event.getUserUid(), EventTopics.USER_REGISTERED);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            span.error(ex);
            log.warn("Sending event {} of user_uid {} was interrupted, sent_at stays NULL until the next run",
                    event.getUid(), event.getUserUid());
            return false;
        } catch (ExecutionException | TimeoutException | KafkaException ex) {
            span.error(ex);
            log.error("Kafka did not acknowledge event {} of user_uid {}, sent_at stays NULL until the next run",
                    event.getUid(), event.getUserUid(), ex);
            return false;
        } catch (RuntimeException ex) {
            span.error(ex);
            log.error("Event {} of user_uid {} was not sent, the outbox waits on it", event.getUid(),
                    event.getUserUid(), ex);
            return false;
        } finally {
            span.end();
        }
    }

    private Span.Builder continueTrace(String traceparent) {
        if (traceparent == null) {
            return tracer.spanBuilder();
        }
        return propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get);
    }
}
