package com.dezxxx.webhook.kafka;

import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.webhook.config.OutboxProperties;
import com.dezxxx.webhook.entity.OutboxEvent;
import com.dezxxx.webhook.exception.OutboxPayloadException;
import com.dezxxx.webhook.repository.OutboxEventRepository;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

// sends the unsent rows of outbox_events. sent_at is set only after the broker acknowledged, so a failure leaves
// the row for the next run: at-least-once, the readers find their row by paymentKey and ignore a repeat
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventPublisher {

    private static final String TRACEPARENT = "traceparent";

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<Object, Object> kafkaTemplate;
    private final OutboxProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final Tracer tracer;
    private final Propagator propagator;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${webhook.outbox.publish-interval}")
    public void publishUnsentEvents() {
        transactionTemplate.executeWithoutResult(status -> publishBatch());
    }

    // in order; the first row Kafka does not take stops the batch, so a later event never overtakes it
    private void publishBatch() {
        for (OutboxEvent event : outboxEventRepository.lockUnsent(properties.batchSize())) {
            if (!send(event)) {
                return;
            }
        }
    }

    // "try": the span scope is opened only to be closed
    @SuppressWarnings("try")
    private boolean send(OutboxEvent event) {
        Span span = continueTrace(event.getTraceparent()).name("publish " + event.getTopic()).start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            kafkaTemplate.send(event.getTopic(), event.getEventKey(), decoded(event))
                    .get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            outboxEventRepository.markSent(event.getUid(), Instant.now(clock));
            log.info("Event {} of payment_key {} sent to {}", event.getUid(), event.getEventKey(), event.getTopic());
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            span.error(ex);
            log.warn("Sending event {} of payment_key {} was interrupted, sent_at stays NULL until the next run",
                    event.getUid(), event.getEventKey());
            return false;
        } catch (ExecutionException | TimeoutException | KafkaException ex) {
            span.error(ex);
            log.error("Kafka did not acknowledge event {} of payment_key {}, sent_at stays NULL until the next run",
                    event.getUid(), event.getEventKey(), ex);
            return false;
        } catch (RuntimeException ex) {
            span.error(ex);
            log.error("Event {} of payment_key {} was not sent, the outbox waits on it: {}",
                    event.getUid(), event.getEventKey(), ex.getMessage(), ex);
            return false;
        } finally {
            span.end();
        }
    }

    private static PaymentStatusUpdated decoded(OutboxEvent event) {
        try {
            return PaymentStatusUpdated.fromByteBuffer(ByteBuffer.wrap(event.getPayload()));
        } catch (IOException ex) {
            throw new OutboxPayloadException("Event " + event.getUid() + " in outbox_events cannot be decoded", ex);
        }
    }

    // the producer span continues the trace of the request that stored the row
    private Span.Builder continueTrace(String traceparent) {
        if (traceparent == null) {
            return tracer.spanBuilder();
        }
        return propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get);
    }
}
