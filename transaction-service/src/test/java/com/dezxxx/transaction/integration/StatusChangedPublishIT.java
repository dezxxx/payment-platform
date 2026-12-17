package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.TransactionFinalStatus;
import com.dezxxx.event.TransactionStatusChanged;
import com.dezxxx.event.TransactionType;
import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.config.ShardDataSources;
import com.dezxxx.transaction.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@DisplayName("TransactionStatusPublisher: outbox_events of both shards → transaction.status.changed against a real Kafka")
class StatusChangedPublishIT extends IntegrationTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    @Autowired
    private ShardDataSources shardDataSources;

    @Test
    @DisplayName("given a PENDING deposit, when its payment succeeds, then TransactionStatusChanged COMPLETED keyed by the user, eventId = the outbox row, sent_at set")
    void completedDepositIsPublished() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto deposit = confirmed(user, createWallet(user), AMOUNT);

        // when
        paymentStatusUpdated(deposit.getTransactionId(), PaymentOutcome.SUCCESS, null);

        // then
        ConsumerRecord<String, Object> message = firstMessage(EventTopics.TRANSACTION_STATUS_CHANGED, user.toString());
        TransactionStatusChanged event = (TransactionStatusChanged) message.value();
        assertThat(event.getTransactionId()).isEqualTo(deposit.getTransactionId());
        assertThat(event.getType()).isEqualTo(TransactionType.DEPOSIT);
        assertThat(event.getStatus()).isEqualTo(TransactionFinalStatus.COMPLETED);
        assertThat(event.getFailureReason()).isNull();
        assertThat(event.getEventId()).isEqualTo(outboxUid(deposit.getTransactionId()));
        awaitSent(deposit.getTransactionId());
    }

    @Test
    @DisplayName("given a PENDING withdrawal, when it is cancelled, then TransactionStatusChanged FAILED with the reason CANCELLED")
    void cancelledWithdrawalIsPublished() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, new BigDecimal("500.00"));
        TransactionConfirmResponseDto withdrawal = confirmedWithdrawal(user, wallet, AMOUNT);

        // when
        cancel(user, withdrawal.getTransactionId()).expectStatus().isOk();

        // then
        TransactionStatusChanged event = (TransactionStatusChanged) firstMessage(
                EventTopics.TRANSACTION_STATUS_CHANGED, user.toString()).value();
        assertThat(event.getType()).isEqualTo(TransactionType.WITHDRAWAL);
        assertThat(event.getStatus()).isEqualTo(TransactionFinalStatus.FAILED);
        assertThat(event.getFailureReason()).isEqualTo("CANCELLED");
        awaitSent(withdrawal.getTransactionId());
    }

    @Test
    @DisplayName("given a completed deposit, when the same outcome comes again, then still one outbox row: a repeat publishes nothing")
    void repeatedOutcomeQueuesOneEvent() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        TransactionConfirmResponseDto deposit = confirmed(user, wallet, AMOUNT);
        paymentStatusUpdated(deposit.getTransactionId(), PaymentOutcome.SUCCESS, null);
        awaitSent(deposit.getTransactionId());

        // when
        paymentStatusUpdated(deposit.getTransactionId(), PaymentOutcome.SUCCESS, null);
        TransactionConfirmResponseDto marker = confirmed(user, wallet, AMOUNT);
        paymentStatusUpdated(deposit.getTransactionId().toString(), marker.getTransactionId(), PaymentOutcome.FAILED,
                "marker");

        // then: the marker behind the repeat in the same partition is done, so the repeat is done too
        awaitSent(marker.getTransactionId());
        assertThat(outboxRows(deposit.getTransactionId())).isEqualTo(1);
    }

    // the row goes into the shard directly: ShardingSphere does not parse the JSONB literal of the test
    @Test
    @DisplayName("given the oldest row of a shard cannot be read, when the publisher runs, then the row is set aside with the reason, transaction.outbox.failed shows it, and the event behind it goes out")
    void setsUnreadableRowAsideAndGoesOn() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto deposit = confirmed(user, createWallet(user), AMOUNT);
        UUID brokenUid = UUID.randomUUID();
        Map.Entry<String, JdbcTemplate> shard = shardOf(deposit.getTransactionId());
        shard.getValue().update("INSERT INTO outbox_events (uid, created_at, transaction_uid, user_uid, event_type,"
                + " payload) VALUES (?, now() - interval '1 day', ?, ?, 'TransactionStatusChanged', '{}')", brokenUid,
                deposit.getTransactionId(), user);

        // when
        paymentStatusUpdated(deposit.getTransactionId(), PaymentOutcome.SUCCESS, null);

        // then
        awaitSent(deposit.getTransactionId());
        Map<String, Object> broken = shard.getValue().queryForMap(
                "SELECT sent_at, failed_at, failure_reason FROM outbox_events WHERE uid = ?", brokenUid);
        assertThat(broken.get("sent_at")).isNull();
        assertThat(broken.get("failed_at")).isNotNull();
        assertThat(broken.get("failure_reason")).isNotNull();
        await().atMost(KAFKA_WAIT).untilAsserted(() -> assertThat(meterRegistry.get("transaction.outbox.failed")
                .tag("shard", shard.getKey()).gauge().value()).isEqualTo(1));
    }

    private Map.Entry<String, JdbcTemplate> shardOf(UUID transactionId) {
        return shardDataSources.byName().entrySet().stream()
                .map(shard -> Map.entry(shard.getKey(), new JdbcTemplate(shard.getValue())))
                .filter(shard -> shard.getValue().queryForObject("SELECT count(*) FROM transactions WHERE uid = ?",
                        Integer.class, transactionId) == 1)
                .findFirst().orElseThrow();
    }

    private void awaitSent(UUID transactionId) {
        await().atMost(KAFKA_WAIT).until(() -> jdbc.queryForObject(
                "SELECT count(*) AS sent FROM outbox_events WHERE transaction_uid = ? AND sent_at IS NOT NULL",
                Integer.class, transactionId) == 1);
    }

    private UUID outboxUid(UUID transactionId) {
        return jdbc.queryForObject("SELECT uid FROM outbox_events WHERE transaction_uid = ?", UUID.class,
                transactionId);
    }

    private int outboxRows(UUID transactionId) {
        return jdbc.queryForObject("SELECT count(*) AS total FROM outbox_events WHERE transaction_uid = ?",
                Integer.class, transactionId);
    }
}
