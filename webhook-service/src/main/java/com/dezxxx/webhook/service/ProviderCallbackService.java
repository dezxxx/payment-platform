package com.dezxxx.webhook.service;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.webhook.entity.OutboxEvent;
import com.dezxxx.webhook.entity.ProviderCallback;
import com.dezxxx.webhook.entity.UnknownCallback;
import com.dezxxx.webhook.entity.UnknownCallbackCause;
import com.dezxxx.webhook.exception.OutboxPayloadException;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.OutboxEventRepository;
import com.dezxxx.webhook.repository.ProviderCallbackRepository;
import com.dezxxx.webhook.repository.UnknownCallbackRepository;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// inbox and outbox in one DB transaction: the notification is stored and its event queued together, or neither
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderCallbackService {

    private static final String TRACEPARENT = "traceparent";

    private final ProviderCallbackRepository providerCallbackRepository;
    private final UnknownCallbackRepository unknownCallbackRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final WebhookMetrics metrics;
    private final Tracer tracer;
    private final Propagator propagator;

    @Transactional
    public void saveCallback(ProviderCallback callback, byte[] body) {
        callback.setPayload(storableText(body));
        if (providerCallbackRepository.insertIfNewEvent(callback) == 0) {
            metrics.receivedAfterCommit(callback.getProvider(), WebhookMetrics.RESULT_DUPLICATE);
            log.info("Callback {} of {} is stored already, nothing written", callback.getProviderEventId(),
                    callback.getProvider());
            return;
        }
        outboxEventRepository.save(paymentStatusUpdatedRow(callback));
        metrics.receivedAfterCommit(callback.getProvider(), WebhookMetrics.RESULT_ACCEPTED);
        log.info("Callback {} of {} accepted: transaction_uid {}, status {}", callback.getProviderEventId(),
                callback.getProvider(), callback.getTransactionUid(), callback.getStatus());
    }

    // kept for support: five resends would bring the same bytes, so the provider gets 200 and no event is made
    @Transactional
    public void saveUnknownCallback(String provider, UnknownCallbackCause cause, String reason, byte[] body) {
        UnknownCallback unknown = new UnknownCallback();
        unknown.setProvider(provider);
        unknown.setCause(cause);
        unknown.setPayload(storableText(body));
        UUID uid = unknownCallbackRepository.save(unknown).getUid();
        metrics.receivedAfterCommit(provider, WebhookMetrics.RESULT_UNKNOWN);
        log.warn("Callback of {} not understood: {} ({}), stored as {}", provider, cause, reason, uid);
    }

    private OutboxEvent paymentStatusUpdatedRow(ProviderCallback callback) {
        PaymentStatusUpdated event = PaymentStatusUpdated.newBuilder()
                .setEventId(UUID.randomUUID())
                .setTransactionUid(callback.getTransactionUid())
                .setExternalId(callback.getExternalId())
                .setStatus(PaymentOutcome.valueOf(callback.getStatus()))
                .setReason(callback.getReason())
                .setOccurredAt(callback.getOccurredAt())
                .build();
        OutboxEvent row = new OutboxEvent();
        row.setUid(event.getEventId());
        row.setTopic(EventTopics.PAYMENT_STATUS_UPDATED);
        row.setEventKey(callback.getTransactionUid().toString());
        row.setPayload(encoded(event));
        row.setTraceparent(currentTraceparent());
        return row;
    }

    private static byte[] encoded(PaymentStatusUpdated event) {
        try {
            ByteBuffer buffer = event.toByteBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        } catch (IOException ex) {
            throw new OutboxPayloadException("PaymentStatusUpdated of payment " + event.getTransactionUid()
                    + " cannot be encoded", ex);
        }
    }

    // the trace of this request lives on in the row until the publisher sends the event
    private String currentTraceparent() {
        Span span = tracer.currentSpan();
        if (span == null) {
            return null;
        }
        Map<String, String> headers = new HashMap<>();
        propagator.inject(span.context(), headers, Map::put);
        return headers.get(TRACEPARENT);
    }

    // PostgreSQL text cannot hold the zero character
    private static String storableText(byte[] body) {
        return new String(body, StandardCharsets.UTF_8).replace('\u0000', '�');
    }
}
