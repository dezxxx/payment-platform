package com.dezxxx.transaction.kafka;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.TransactionFinalStatus;
import com.dezxxx.event.TransactionStatusChanged;
import com.dezxxx.event.TransactionType;
import com.dezxxx.transaction.config.OutboxProperties;
import com.dezxxx.transaction.config.ShardDataSources;
import com.dezxxx.transaction.metrics.TransactionMetrics;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.KafkaException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

// sends the unsent rows of outbox_events, each shard on its own: a shard that is down stops only its own events.
// sent_at is set only after the broker acknowledged, so a failure leaves the row for the next run: at-least-once,
// the readers deduplicate by eventId (the row's uid). A row that cannot be turned into an event would fail on every
// run, so it is set aside with the reason
@Slf4j
@Component
@RequiredArgsConstructor
public class TransactionStatusPublisher {

    private static final String TRACEPARENT = "traceparent";

    private static final String SELECT_UNSENT = """
            SELECT uid, transaction_uid, payload::text AS payload, traceparent FROM outbox_events
            WHERE sent_at IS NULL AND failed_at IS NULL ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED
            """;

    private static final String MARK_SENT = "UPDATE outbox_events SET sent_at = ? WHERE uid = ?";

    private static final String MARK_FAILED =
            "UPDATE outbox_events SET failed_at = ?, failure_reason = ? WHERE uid = ?";

    private static final int FAILURE_REASON_MAX_LENGTH = 255;

    private static final String COUNT_UNSENT =
            "SELECT count(*) FROM outbox_events WHERE sent_at IS NULL AND failed_at IS NULL";

    private static final String COUNT_FAILED = "SELECT count(*) FROM outbox_events WHERE failed_at IS NOT NULL";

    // a shard that cannot be counted shows -1: TransactionOutboxNotDrained fires on any value but 0
    private static final long COUNT_UNKNOWN = -1;

    private final ShardDataSources shardDataSources;
    private final KafkaTemplate<Object, Object> kafkaTemplate;
    private final OutboxProperties properties;
    private final ObjectMapper objectMapper;
    private final TransactionMetrics metrics;
    private final Tracer tracer;
    private final Propagator propagator;
    private final Clock clock;

    // built on the first run: ShardingSphere opens the shard pools with the application context
    private List<ShardOutbox> shards;

    @Scheduled(fixedDelayString = "${transaction.outbox.publish-interval}")
    public void publishUnsentEvents() {
        for (ShardOutbox shard : shards()) {
            try {
                shard.transactions().executeWithoutResult(status -> publishBatch(shard));
            } catch (RuntimeException ex) {
                log.error("Events of shard {} were not sent, they wait; the other shard is sent as usual: {}",
                        shard.name(), ex.getMessage(), ex);
            }
            metrics.outboxUnsent(shard.name(), count(shard, COUNT_UNSENT));
            metrics.outboxFailed(shard.name(), count(shard, COUNT_FAILED));
        }
    }

    private long count(ShardOutbox shard, String query) {
        try {
            return shard.jdbc().queryForObject(query, Long.class);
        } catch (DataAccessException ex) {
            log.error("Shard {} is unavailable, its outbox events cannot be counted", shard.name(), ex);
            return COUNT_UNKNOWN;
        }
    }

    // in order; the first row Kafka does not take stops the batch of this shard, so a later event of a user never
    // overtakes an earlier one
    private void publishBatch(ShardOutbox shard) {
        List<OutboxRow> rows = shard.jdbc().query(SELECT_UNSENT, (resultSet, rowNumber) -> new OutboxRow(
                resultSet.getObject("uid", UUID.class), resultSet.getObject("transaction_uid", UUID.class),
                resultSet.getString("payload"), resultSet.getString("traceparent")), properties.batchSize());
        for (OutboxRow row : rows) {
            TransactionStatusChanged event;
            try {
                event = eventOf(row);
            } catch (RuntimeException ex) {
                setAside(shard, row, ex);
                continue;
            }
            if (!send(row, event)) {
                return;
            }
            shard.jdbc().update(MARK_SENT, Timestamp.from(Instant.now(clock)), row.uid());
        }
    }

    // support clears failed_at when the cause is gone, and the row is sent again
    private void setAside(ShardOutbox shard, OutboxRow row, RuntimeException ex) {
        String reason = ex.toString();
        shard.jdbc().update(MARK_FAILED, Timestamp.from(Instant.now(clock)),
                reason.substring(0, Math.min(reason.length(), FAILURE_REASON_MAX_LENGTH)), row.uid());
        log.error("Event {} of transaction {} cannot be read, set aside in outbox_events of shard {}: {}",
                row.uid(), row.transactionUid(), shard.name(), reason, ex);
    }

    // "try": the span scope is opened only to be closed
    @SuppressWarnings("try")
    private boolean send(OutboxRow row, TransactionStatusChanged event) {
        Span span = continueTrace(row.traceparent()).name("publish " + EventTopics.TRANSACTION_STATUS_CHANGED).start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            kafkaTemplate.send(EventTopics.TRANSACTION_STATUS_CHANGED, event.getUserUid().toString(), event)
                    .get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            log.info("TransactionStatusChanged {} of transaction {} sent: {}", row.uid(), row.transactionUid(),
                    event.getStatus());
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            span.error(ex);
            log.warn("Sending event {} of transaction {} was interrupted, sent_at stays NULL until the next run",
                    row.uid(), row.transactionUid());
            return false;
        } catch (ExecutionException | TimeoutException | KafkaException ex) {
            span.error(ex);
            log.error("Kafka did not acknowledge event {} of transaction {}, sent_at stays NULL until the next run",
                    row.uid(), row.transactionUid(), ex);
            return false;
        } catch (RuntimeException ex) {
            span.error(ex);
            log.error("Event {} of transaction {} was not sent, the shard's outbox waits on it: {}",
                    row.uid(), row.transactionUid(), ex.getMessage(), ex);
            return false;
        } finally {
            span.end();
        }
    }

    private TransactionStatusChanged eventOf(OutboxRow row) {
        TransactionStatusChangedPayload payload = objectMapper.readValue(row.payload(),
                TransactionStatusChangedPayload.class);
        return TransactionStatusChanged.newBuilder()
                .setEventId(row.uid())
                .setTransactionId(payload.transactionId())
                .setUserUid(payload.userUid())
                .setType(TransactionType.valueOf(payload.type()))
                .setStatus(TransactionFinalStatus.valueOf(payload.status()))
                .setFailureReason(payload.failureReason())
                .setOccurredAt(payload.occurredAt())
                .build();
    }

    // the producer span continues the trace of the request or the event that changed the status
    private Span.Builder continueTrace(String traceparent) {
        if (traceparent == null) {
            return tracer.spanBuilder();
        }
        return propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get);
    }

    private List<ShardOutbox> shards() {
        if (shards == null) {
            shards = shardDataSources.byName().entrySet().stream()
                    .map(shard -> new ShardOutbox(shard.getKey(), new JdbcTemplate(shard.getValue()),
                            new TransactionTemplate(new DataSourceTransactionManager(shard.getValue()))))
                    .toList();
        }
        return shards;
    }

    private record ShardOutbox(String name, JdbcTemplate jdbc, TransactionTemplate transactions) {
    }

    private record OutboxRow(UUID uid, UUID transactionUid, String payload, String traceparent) {
    }
}
