package com.dezxxx.payment.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.payment.integration.support.IntegrationTest;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Kafka → payment: the outcome event applied under the row lock, an unknown payment to the dead letters")
class PaymentStatusUpdatedIT extends IntegrationTest {

    private static final String DEAD_LETTERS = "payment.status.updated.payment-service.dlt";

    @Test
    @DisplayName("given a PENDING payment, when SUCCESS comes, then SUCCESS and payment.finished counted once")
    void pendingBecomesSuccess() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        jdbc.update("UPDATE payments SET status = 'PENDING' WHERE transaction_uid = ?", transactionUid);
        double finishedBefore = counted("payment.finished", "type", "DEPOSIT", "status", "SUCCESS");

        // when
        publish(transactionUid, PaymentOutcome.SUCCESS, null);

        // then
        awaitStatus(transactionUid, "SUCCESS");
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.finished", "type", "DEPOSIT", "status", "SUCCESS"))
                        .isEqualTo(finishedBefore + 1));
    }

    @Test
    @DisplayName("given a NEW payment, when SUCCESS comes first, then SUCCESS with the provider's id from the event")
    void newBecomesSuccessWithProviderId() {
        // given
        UUID transactionUid = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);

        // when
        publish(transactionUid, externalId, PaymentOutcome.SUCCESS, null);

        // then
        awaitStatus(transactionUid, "SUCCESS");
        assertThat(paymentRow(transactionUid)).containsEntry("external_id", externalId);
    }

    @Test
    @DisplayName("given a PENDING withdrawal, when FAILED comes with a reason, then FAILED with that reason")
    void pendingBecomesFailed() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        jdbc.update("UPDATE payments SET status = 'PENDING' WHERE transaction_uid = ?", transactionUid);

        // when
        publish(transactionUid, PaymentOutcome.FAILED, "INSUFFICIENT_FUNDS");

        // then
        awaitStatus(transactionUid, "FAILED");
        assertThat(paymentRow(transactionUid)).containsEntry("failure_reason", "INSUFFICIENT_FUNDS");
    }

    @Test
    @DisplayName("given a SUCCESS withdrawal, when SUCCESS comes again, then nothing changes and payment.finished is not counted again")
    void repeatedOutcomeChangesNothing() {
        // given: a withdrawal, so the deposit marker of the previous test is not in its counter
        UUID transactionUid = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        double finishedBefore = counted("payment.finished", "type", "WITHDRAWAL", "status", "SUCCESS") + 1;
        publish(transactionUid, externalId, PaymentOutcome.SUCCESS, null);
        awaitStatus(transactionUid, "SUCCESS");
        // the counter grows after the commit, a moment after the row
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.finished", "type", "WITHDRAWAL", "status", "SUCCESS")).isEqualTo(finishedBefore));

        // when
        publish(transactionUid, externalId, PaymentOutcome.SUCCESS, null);

        // then
        awaitEventsBehindApplied();
        assertThat(paymentRow(transactionUid)).containsEntry("status", "SUCCESS");
        assertThat(counted("payment.finished", "type", "WITHDRAWAL", "status", "SUCCESS")).isEqualTo(finishedBefore);
    }

    @Test
    @DisplayName("given a FAILED payment, when SUCCESS comes, then it stays FAILED and payment.inconsistent grows by 1")
    void oppositeOutcomeIsInconsistent() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        jdbc.update("UPDATE payments SET status = 'FAILED', failure_reason = 'PROVIDER_UNAVAILABLE'"
                + " WHERE transaction_uid = ?", transactionUid);
        double inconsistentBefore = counted("payment.inconsistent");

        // when
        publish(transactionUid, PaymentOutcome.SUCCESS, null);

        // then
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.inconsistent")).isEqualTo(inconsistentBefore + 1));
        assertThat(paymentRow(transactionUid)).containsEntry("status", "FAILED");
    }

    @Test
    @DisplayName("given no payment with the key, when an event comes, then it goes to the dead letters, is counted, and the next event is still applied")
    void unknownPaymentGoesToDeadLetters() {
        // given
        UUID unknownKey = UUID.randomUUID();
        double deadLettersBefore = counted("payment.events.dead.letter", "topic", EventTopics.PAYMENT_STATUS_UPDATED);

        // when
        publish(unknownKey, PaymentOutcome.SUCCESS, null);

        // then
        PaymentStatusUpdated deadLetter =
                (PaymentStatusUpdated) firstMessage(DEAD_LETTERS, unknownKey.toString()).value();
        assertThat(deadLetter.getTransactionUid()).isEqualTo(unknownKey);
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.events.dead.letter", "topic", EventTopics.PAYMENT_STATUS_UPDATED))
                        .isEqualTo(deadLettersBefore + 1));
        awaitEventsBehindApplied();
    }

    @Test
    @DisplayName("given a PENDING payment keeping its provider id, when SUCCESS comes with another id, then the event is in the dead letters, the payment stays PENDING, and its own outcome is still applied")
    void otherProviderPaymentGoesToDeadLetters() {
        // given
        UUID transactionUid = UUID.randomUUID();
        UUID ownId = UUID.randomUUID();
        UUID otherId = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        jdbc.update("UPDATE payments SET status = 'PENDING', external_id = ? WHERE transaction_uid = ?", ownId,
                transactionUid);

        // when
        publish(transactionUid, otherId, PaymentOutcome.SUCCESS, null);

        // then
        PaymentStatusUpdated deadLetter =
                (PaymentStatusUpdated) firstMessage(DEAD_LETTERS, transactionUid.toString()).value();
        assertThat(deadLetter.getExternalId()).isEqualTo(otherId);
        assertThat(paymentRow(transactionUid)).containsEntry("status", "PENDING")
                .containsEntry("external_id", ownId);

        // and its own outcome
        publish(transactionUid, ownId, PaymentOutcome.SUCCESS, null);
        awaitStatus(transactionUid, "SUCCESS");
    }

    private void publish(UUID transactionUid, PaymentOutcome outcome, String reason) {
        publish(transactionUid, UUID.randomUUID(), outcome, reason);
    }

    private void publish(UUID transactionUid, UUID externalId, PaymentOutcome outcome, String reason) {
        kafkaTemplate.send(EventTopics.PAYMENT_STATUS_UPDATED, transactionUid.toString(),
                event(transactionUid, externalId, outcome, reason));
    }

    // the topic has one partition: when an event sent last is applied, every event before it was handled
    private void awaitEventsBehindApplied() {
        UUID marker = UUID.randomUUID();
        insertNew(marker, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        publish(marker, PaymentOutcome.SUCCESS, null);
        awaitStatus(marker, "SUCCESS");
    }

    private void awaitStatus(UUID transactionUid, String status) {
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(paymentRow(transactionUid)).containsEntry("status", status));
    }

    private static PaymentStatusUpdated event(UUID transactionUid, UUID externalId, PaymentOutcome outcome,
                                              String reason) {
        return PaymentStatusUpdated.newBuilder()
                .setEventId(UUID.randomUUID())
                .setTransactionUid(transactionUid)
                .setExternalId(externalId)
                .setStatus(outcome)
                .setReason(reason)
                .setOccurredAt(Instant.now())
                .build();
    }
}
