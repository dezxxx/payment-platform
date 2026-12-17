package com.dezxxx.individuals.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.integration.support.IntegrationTest;
import com.dezxxx.individuals.integration.support.StubPaymentService;
import com.dezxxx.individuals.integration.support.StubTransactionService.Received;
import com.dezxxx.individuals.scheduler.PaymentRecoveryScheduler;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import reactor.test.StepVerifier;

@DisplayName("Recovery of PENDING transactions: the payment is created or its refusal delivered without a request of the client")
class PaymentRecoveryIT extends IntegrationTest {

    private static final UUID USER_UID = UUID.fromString("5d0c7b1e-2f3a-4b5c-8d9e-0f1a2b3c4d5e");

    private static final UUID TRANSACTION_ID = UUID.fromString("7c9e6679-7425-40de-944b-e07fc1f90ae7");

    private static final String PENDING_WITHDRAWAL = """
            [{"userUid":"%s","type":"withdrawal","transaction":{"transactionId":"%s","status":"PENDING",\
            "amount":100.00,"currencyCode":"USD"}}]"""
            .formatted(USER_UID, TRANSACTION_ID);

    private static final String PAYMENT = """
            {"paymentId":"5a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","transactionUid":"%s","type":"WITHDRAWAL",\
            "status":"%s","externalId":"%s","amount":100.00,"currencyCode":"USD",\
            "createdAt":"2026-12-08T10:00:00Z","updatedAt":"2026-12-08T10:00:00Z"}""";

    @Autowired
    private PaymentRecoveryScheduler scheduler;

    @BeforeEach
    void freshStubs() {
        TRANSACTION_SERVICE.reset();
        PAYMENT_SERVICE.reset();
        TRANSACTION_SERVICE.answerPathEndingWith("/pending/claim", 200, PENDING_WITHDRAWAL);
    }

    @Test
    @DisplayName("given a withdrawal whose payment was never created, when the recovery runs, then payment-service gets the same transactionUid, the amount to pay out and the user, and the provider's id is kept")
    void createsLostPayment() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/provider-payment", 200, """
                {"transactionId":"%s","externalId":"%s"}"""
                .formatted(TRANSACTION_ID, StubPaymentService.EXTERNAL_ID));

        // when
        recover();

        // then
        assertThat(PAYMENT_SERVICE.paymentsCreated()).singleElement().satisfies(call -> {
            assertThat(call.authorization()).startsWith("Bearer ");
            assertThat(call.body()).contains("\"transactionUid\":\"" + TRANSACTION_ID + "\"",
                    "\"userUid\":\"" + USER_UID + "\"", "\"type\":\"WITHDRAWAL\"", "\"amount\":100.0");
        });
        assertThat(callsTo("/provider-payment")).singleElement()
                .satisfies(call -> assertThat(call.userUid()).isEqualTo(USER_UID.toString()));
        assertThat(callsTo("/cancel")).isEmpty();
    }

    @Test
    @DisplayName("given the provider refused the payment on a check of payment-service, when the recovery runs, then the withdrawal is cancelled for its user")
    void deliversLateRefusal() {
        // given
        PAYMENT_SERVICE.answerPayment(200, payment("FAILED"));
        TRANSACTION_SERVICE.answerPathEndingWith("/cancel", 200, finished("FAILED"));

        // when
        recover();

        // then
        assertThat(callsTo("/cancel")).singleElement()
                .satisfies(call -> assertThat(call.userUid()).isEqualTo(USER_UID.toString()));
    }

    @Test
    @DisplayName("given the cancel fails, when the recovery runs again, then the refusal is delivered again")
    void repeatsFailedDelivery() {
        // given
        PAYMENT_SERVICE.answerPayment(200, payment("FAILED"));
        TRANSACTION_SERVICE.answerProblemPathEndingWith("/cancel", 500, "INTERNAL_ERROR");
        recover();

        // when
        TRANSACTION_SERVICE.answerPathEndingWith("/cancel", 200, finished("FAILED"));
        recover();

        // then
        assertThat(callsTo("/cancel")).hasSize(2);
    }

    @Test
    @DisplayName("given the payment is SUCCESS but the transaction is PENDING, when the recovery runs, then the transaction is completed with the provider's id")
    void completesPaid() {
        // given
        PAYMENT_SERVICE.answerPayment(200, payment("SUCCESS"));
        TRANSACTION_SERVICE.answerPathEndingWith("/complete", 200, finished("COMPLETED"));

        // when
        recover();

        // then
        assertThat(callsTo("/complete")).singleElement().satisfies(call -> assertThat(call.body())
                .contains("\"externalId\":\"" + StubPaymentService.EXTERNAL_ID + "\""));
        assertThat(callsTo("/cancel")).isEmpty();
    }

    @Test
    @DisplayName("given payment-service still fails, when the recovery runs, then nothing is cancelled: the payment may exist")
    void leavesUnknownOutcome() {
        // given
        PAYMENT_SERVICE.answerPaymentProblem(500, "INTERNAL_ERROR");

        // when
        recover();

        // then
        assertThat(PAYMENT_SERVICE.paymentsCreated()).hasSize(1);
        assertThat(callsTo("/cancel")).isEmpty();
        assertThat(callsTo("/complete")).isEmpty();
    }

    private void recover() {
        StepVerifier.create(scheduler.recoverPendingPayments()).verifyComplete();
    }

    private static String payment(String status) {
        return PAYMENT.formatted(TRANSACTION_ID, status, StubPaymentService.EXTERNAL_ID);
    }

    private static String finished(String status) {
        return "{\"transactionId\":\"%s\",\"status\":\"%s\"}".formatted(TRANSACTION_ID, status);
    }

    private static List<Received> callsTo(String pathEnd) {
        return TRANSACTION_SERVICE.received().stream().filter(call -> call.uri().endsWith(pathEnd)).toList();
    }
}
