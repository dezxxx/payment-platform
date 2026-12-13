package com.dezxxx.payment.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.payment.integration.support.IntegrationTest;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Reconciliation → provider: a NEW payment is asked again with the same externalId")
class PaymentReconciliationIT extends IntegrationTest {

    private static final Duration CHECK_WAIT = Duration.ofSeconds(10);

    @Test
    @DisplayName("given a due NEW deposit, when the provider answers 200 with its id, then PENDING with that id and one check counted")
    void checkFindsOperation() {
        // given
        UUID paymentKey = UUID.randomUUID();
        UUID providerPaymentId = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        providerAnswers(TRANSACTIONS, created(providerPaymentId, paymentKey).withStatus(200));
        double acceptedBefore = counted("payment.reconcile", "type", "DEPOSIT", "result", "accepted");

        // when
        makeDueForCheck(paymentKey, 0);

        // then
        await().atMost(CHECK_WAIT).until(() -> "PENDING".equals(paymentRow(paymentKey).get("status")));
        assertThat(paymentRow(paymentKey)).containsEntry("provider_payment_id", providerPaymentId);
        assertThat(providerCalls(TRANSACTIONS, paymentKey)).hasSize(1);
        assertThat(providerCalls(TRANSACTIONS, paymentKey).getFirst().getBodyAsString())
                .contains("\"externalId\":\"" + paymentKey + "\"");
        assertThat(jdbc.queryForObject("SELECT check_attempts FROM payments WHERE payment_key = ?", Integer.class,
                paymentKey)).isEqualTo(1);
        assertThat(counted("payment.reconcile", "type", "DEPOSIT", "result", "accepted"))
                .isEqualTo(acceptedBefore + 1);
    }

    @Test
    @DisplayName("given a due NEW withdrawal, when the provider refuses it, then FAILED PROVIDER_REJECTED and payment.reconcile{rejected}")
    void checkRefused() {
        // given
        UUID paymentKey = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        providerAnswers(PAYOUTS, refused(400, "LIMIT_EXCEEDED"));
        double rejectedBefore = counted("payment.reconcile", "type", "WITHDRAWAL", "result", "rejected");

        // when
        makeDueForCheck(paymentKey, 0);

        // then
        await().atMost(CHECK_WAIT).until(() -> "FAILED".equals(paymentRow(paymentKey).get("status")));
        assertThat(paymentRow(paymentKey)).containsEntry("failure_reason", "PROVIDER_REJECTED");
        assertThat(counted("payment.reconcile", "type", "WITHDRAWAL", "result", "rejected"))
                .isEqualTo(rejectedBefore + 1);
    }

    @Test
    @DisplayName("given a due NEW deposit after 2 checks, when the provider answers 500 again, then still NEW, 3 checks, the next pause 8 times the first")
    void checkWithoutResultWaits() {
        // given
        UUID paymentKey = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        providerAnswers(TRANSACTIONS, refused(500, "INTERNAL_ERROR"));

        // when
        makeDueForCheck(paymentKey, 2);

        // then
        await().atMost(CHECK_WAIT).until(() -> jdbc.queryForObject(
                "SELECT check_attempts FROM payments WHERE payment_key = ?", Integer.class, paymentKey) == 3);
        assertThat(paymentRow(paymentKey)).containsEntry("status", "NEW");
        assertThat(jdbc.queryForObject("SELECT next_check_at > now() + interval '1 hour' FROM payments"
                + " WHERE payment_key = ?", Boolean.class, paymentKey)).isTrue();
    }

    @Test
    @DisplayName("given a NEW payment with every check used up, when the reconciliation runs, then the provider is not asked and payment.new.stale counts it")
    void usedUpChecksGoToSupport() {
        // given
        UUID paymentKey = UUID.randomUUID();
        insertNew(paymentKey, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);

        double staleBefore = meterRegistry.get("payment.new.stale").gauge().value();

        // when
        makeDueForCheck(paymentKey, 4);

        // then
        await().atMost(CHECK_WAIT).until(() -> meterRegistry.get("payment.new.stale").gauge().value() > staleBefore);
        assertThat(providerCalls(TRANSACTIONS, paymentKey)).isEmpty();
        assertThat(paymentRow(paymentKey)).containsEntry("status", "NEW");
    }
}
