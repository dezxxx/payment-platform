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
        UUID paymentKey = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        jdbc.update("UPDATE payments SET status = 'PENDING' WHERE payment_key = ?", paymentKey);
        double finishedBefore = counted("payment.finished", "type", "DEPOSIT", "status", "SUCCESS");

        // when
        publish(paymentKey, PaymentOutcome.SUCCESS, null);

        // then
        awaitStatus(paymentKey, "SUCCESS");
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.finished", "type", "DEPOSIT", "status", "SUCCESS"))
                        .isEqualTo(finishedBefore + 1));
    }

    @Test
    @DisplayName("given a NEW payment, when SUCCESS comes first, then SUCCESS with the provider's id from the event")
    void newBecomesSuccessWithProviderId() {
        // given
        UUID paymentKey = UUID.randomUUID();
        UUID providerPaymentId = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);

        // when
        kafkaTemplate.send(EventTopics.PAYMENT_STATUS_UPDATED, paymentKey.toString(),
                event(paymentKey, providerPaymentId, PaymentOutcome.SUCCESS, null));

        // then
        awaitStatus(paymentKey, "SUCCESS");
        assertThat(paymentRow(paymentKey)).containsEntry("provider_payment_id", providerPaymentId);
    }

    @Test
    @DisplayName("given a PENDING withdrawal, when FAILED comes with a reason, then FAILED with that reason")
    void pendingBecomesFailed() {
        // given
        UUID paymentKey = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        jdbc.update("UPDATE payments SET status = 'PENDING' WHERE payment_key = ?", paymentKey);

        // when
        publish(paymentKey, PaymentOutcome.FAILED, "INSUFFICIENT_FUNDS");

        // then
        awaitStatus(paymentKey, "FAILED");
        assertThat(paymentRow(paymentKey)).containsEntry("failure_reason", "INSUFFICIENT_FUNDS");
    }

    @Test
    @DisplayName("given a SUCCESS withdrawal, when SUCCESS comes again, then nothing changes and payment.finished is not counted again")
    void repeatedOutcomeChangesNothing() {
        // given: a withdrawal, so the deposit marker of the previous test is not in its counter
        UUID paymentKey = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        double finishedBefore = counted("payment.finished", "type", "WITHDRAWAL", "status", "SUCCESS") + 1;
        publish(paymentKey, PaymentOutcome.SUCCESS, null);
        awaitStatus(paymentKey, "SUCCESS");
        // the counter grows after the commit, a moment after the row
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.finished", "type", "WITHDRAWAL", "status", "SUCCESS")).isEqualTo(finishedBefore));

        // when
        publish(paymentKey, PaymentOutcome.SUCCESS, null);

        // then
        awaitEventsBehindApplied();
        assertThat(paymentRow(paymentKey)).containsEntry("status", "SUCCESS");
        assertThat(counted("payment.finished", "type", "WITHDRAWAL", "status", "SUCCESS")).isEqualTo(finishedBefore);
    }

    @Test
    @DisplayName("given a FAILED payment, when SUCCESS comes, then it stays FAILED and payment.inconsistent grows by 1")
    void oppositeOutcomeIsInconsistent() {
        // given
        UUID paymentKey = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        jdbc.update("UPDATE payments SET status = 'FAILED', failure_reason = 'PROVIDER_UNAVAILABLE'"
                + " WHERE payment_key = ?", paymentKey);
        double inconsistentBefore = counted("payment.inconsistent");

        // when
        publish(paymentKey, PaymentOutcome.SUCCESS, null);

        // then
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.inconsistent")).isEqualTo(inconsistentBefore + 1));
        assertThat(paymentRow(paymentKey)).containsEntry("status", "FAILED");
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
        assertThat(deadLetter.getPaymentKey()).isEqualTo(unknownKey);
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(counted("payment.events.dead.letter", "topic", EventTopics.PAYMENT_STATUS_UPDATED))
                        .isEqualTo(deadLettersBefore + 1));
        awaitEventsBehindApplied();
    }

    private void publish(UUID paymentKey, PaymentOutcome outcome, String reason) {
        kafkaTemplate.send(EventTopics.PAYMENT_STATUS_UPDATED, paymentKey.toString(),
                event(paymentKey, UUID.randomUUID(), outcome, reason));
    }

    // the topic has one partition: when an event sent last is applied, every event before it was handled
    private void awaitEventsBehindApplied() {
        UUID marker = UUID.randomUUID();
        insertNew(marker, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        publish(marker, PaymentOutcome.SUCCESS, null);
        awaitStatus(marker, "SUCCESS");
    }

    private void awaitStatus(UUID paymentKey, String status) {
        await().atMost(KAFKA_WAIT).untilAsserted(() ->
                assertThat(paymentRow(paymentKey)).containsEntry("status", status));
    }

    private static PaymentStatusUpdated event(UUID paymentKey, UUID providerPaymentId, PaymentOutcome outcome,
                                              String reason) {
        return PaymentStatusUpdated.newBuilder()
                .setEventId(UUID.randomUUID())
                .setPaymentKey(paymentKey)
                .setProviderPaymentId(providerPaymentId)
                .setStatus(outcome)
                .setReason(reason)
                .setOccurredAt(Instant.now())
                .build();
    }
}
