package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.TransactionFinalStatus;
import com.dezxxx.event.TransactionStatusChanged;
import com.dezxxx.event.TransactionType;
import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TransactionStatusPublisher: outbox_events of both shards → transaction.status.changed against a real Kafka")
class StatusChangedPublishIT extends IntegrationTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    @Test
    @DisplayName("given a PENDING deposit, when its payment succeeds, then TransactionStatusChanged COMPLETED keyed by the user, eventId = the outbox row, sent_at set")
    void completedDepositIsPublished() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto deposit = confirmed(user, createWallet(user), AMOUNT);

        // when
        paymentStatusUpdated(deposit.getPaymentKey(), PaymentOutcome.SUCCESS, null);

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
        paymentStatusUpdated(deposit.getPaymentKey(), PaymentOutcome.SUCCESS, null);
        awaitSent(deposit.getTransactionId());

        // when
        paymentStatusUpdated(deposit.getPaymentKey(), PaymentOutcome.SUCCESS, null);
        TransactionConfirmResponseDto marker = confirmed(user, wallet, AMOUNT);
        paymentStatusUpdated(deposit.getPaymentKey().toString(), marker.getPaymentKey(), PaymentOutcome.FAILED,
                "marker");

        // then: the marker behind the repeat in the same partition is done, so the repeat is done too
        awaitSent(marker.getTransactionId());
        assertThat(outboxRows(deposit.getTransactionId())).isEqualTo(1);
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
