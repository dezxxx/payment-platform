package com.dezxxx.payment.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.integration.support.IntegrationTest;
import com.dezxxx.payment.repository.PaymentRepository;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@DisplayName("Reconciliation → provider: a NEW payment is asked again with the same transactionUid")
class PaymentReconciliationIT extends IntegrationTest {

    @Autowired
    private PaymentRepository paymentRepository;

    private static final Duration CHECK_WAIT = Duration.ofSeconds(10);

    @Test
    @DisplayName("given a due NEW deposit, when the provider answers 200 with its id, then PENDING with that id, and the checks start anew for its final status")
    void checkFindsOperation() {
        // given
        UUID transactionUid = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        providerAnswers(TRANSACTIONS, created(externalId, transactionUid).withStatus(200));
        double acceptedBefore = counted("payment.reconcile", "type", "DEPOSIT", "result", "accepted");

        // when
        makeDueForCheck(transactionUid, 0);

        // then
        await().atMost(CHECK_WAIT).until(() -> "PENDING".equals(paymentRow(transactionUid).get("status")));
        assertThat(paymentRow(transactionUid)).containsEntry("external_id", externalId);
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).hasSize(1);
        assertThat(providerCalls(TRANSACTIONS, transactionUid).getFirst().getBodyAsString())
                .contains("\"transactionUid\":\"" + transactionUid + "\"");
        assertThat(jdbc.queryForObject("SELECT check_attempts FROM payments WHERE transaction_uid = ?", Integer.class,
                transactionUid)).isZero();
        assertThat(counted("payment.reconcile", "type", "DEPOSIT", "result", "accepted"))
                .isEqualTo(acceptedBefore + 1);
    }

    @Test
    @DisplayName("given a due NEW withdrawal, when the provider refuses it, then FAILED PROVIDER_REJECTED and payment.reconcile{rejected}")
    void checkRefused() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        providerAnswers(PAYOUTS, refused(400, "LIMIT_EXCEEDED"));
        double rejectedBefore = counted("payment.reconcile", "type", "WITHDRAWAL", "result", "rejected");

        // when
        makeDueForCheck(transactionUid, 0);

        // then
        await().atMost(CHECK_WAIT).until(() -> "FAILED".equals(paymentRow(transactionUid).get("status")));
        assertThat(paymentRow(transactionUid)).containsEntry("failure_reason", "PROVIDER_REJECTED");
        assertThat(counted("payment.reconcile", "type", "WITHDRAWAL", "result", "rejected"))
                .isEqualTo(rejectedBefore + 1);
    }

    @Test
    @DisplayName("given a due NEW deposit after 2 checks, when the provider answers 500 again, then still NEW, 3 checks, the next pause is the longest one")
    void checkWithoutResultWaits() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        providerAnswers(TRANSACTIONS, refused(500, "INTERNAL_ERROR"));

        // when
        makeDueForCheck(transactionUid, 2);

        // then
        await().atMost(CHECK_WAIT).until(() -> jdbc.queryForObject(
                "SELECT check_attempts FROM payments WHERE transaction_uid = ?", Integer.class, transactionUid) == 3);
        assertThat(paymentRow(transactionUid)).containsEntry("status", "NEW");
        assertThat(minutesToNextCheck(transactionUid)).isBetween(9.0, 10.0);
    }

    @Test
    @DisplayName("given a NEW payment after 4 checks, when the provider is down again, then it is still asked, the next pause is 10 minutes and payment.new.stale counts it")
    void checksNeverStop() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "DEPOSIT", "500.00", CARD);
        providerAnswers(TRANSACTIONS, refused(500, "INTERNAL_ERROR"));
        double staleBefore = meterRegistry.get("payment.new.stale").gauge().value();

        // when
        makeDueForCheck(transactionUid, 4);

        // then
        await().atMost(CHECK_WAIT).until(() -> meterRegistry.get("payment.new.stale").gauge().value() > staleBefore);
        await().atMost(CHECK_WAIT).until(() -> !providerCalls(TRANSACTIONS, transactionUid).isEmpty());
        assertThat(paymentRow(transactionUid)).containsEntry("status", "NEW");
        assertThat(minutesToNextCheck(transactionUid)).isBetween(9.0, 10.0);
    }

    @Test
    @DisplayName("given a NEW withdrawal an earlier call may have created, when the check gets 401, then it stays NEW: wrong credentials are not a refusal")
    void unauthorizedCheckIsNotRefusal() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        providerAnswers(PAYOUTS, refused(401, "UNAUTHORIZED"));

        // when
        makeDueForCheck(transactionUid, 0);

        // then
        await().atMost(CHECK_WAIT).until(() -> !providerCalls(PAYOUTS, transactionUid).isEmpty());
        await().during(Duration.ofSeconds(1)).atMost(CHECK_WAIT)
                .until(() -> "NEW".equals(paymentRow(transactionUid).get("status")));
    }

    @Test
    @DisplayName("given a NEW withdrawal a check has taken, when the first call ends late without reaching the provider, then it stays NEW: the check may have had it accepted")
    void lateFirstCallDoesNotFail() {
        // given
        UUID transactionUid = UUID.randomUUID();
        insertNew(transactionUid, UUID.randomUUID(), "WITHDRAWAL", "500.00", null);
        jdbc.update("UPDATE payments SET check_attempts = 1 WHERE transaction_uid = ?", transactionUid);

        // when
        int updated = paymentRepository.markFailedBeforeChecks(transactionUid, "PROVIDER_UNAVAILABLE");

        // then
        assertThat(updated).isZero();
        assertThat(paymentRow(transactionUid)).containsEntry("status", "NEW");
    }

    @Test
    @DisplayName("given a PENDING withdrawal whose notification was lost, when the provider shows FAILED, then the payment is FAILED and a repeated create answers 200 with it")
    void pendingFinishedByCheck() {
        // given
        UUID transactionUid = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();
        providerAnswers(PAYOUTS, created(externalId, transactionUid));
        CreatePaymentRequestDto request = withdrawal(transactionUid, "500.00");
        create(request).expectStatus().isCreated();
        PROVIDER.stubFor(get(urlEqualTo(PAYOUTS + "/" + externalId)).willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("{\"uid\":\"" + externalId + "\",\"merchantId\":\"" + MERCHANT_ID
                        + "\",\"amount\":500.00,\"currency\":\"UAH\",\"status\":\"FAILED\","
                        + "\"createdAt\":\"2026-12-08T10:00:00Z\",\"transactionUid\":\"" + transactionUid + "\"}")));

        // when
        makeDueForCheck(transactionUid, 0);

        // then
        await().atMost(CHECK_WAIT).until(() -> "FAILED".equals(paymentRow(transactionUid).get("status")));
        create(request).expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("FAILED");
        assertThat(providerCalls(PAYOUTS, transactionUid)).hasSize(1);
    }

    private double minutesToNextCheck(UUID transactionUid) {
        return jdbc.queryForObject("SELECT extract(epoch FROM next_check_at - now()) / 60 FROM payments"
                + " WHERE transaction_uid = ?", Double.class, transactionUid);
    }
}
