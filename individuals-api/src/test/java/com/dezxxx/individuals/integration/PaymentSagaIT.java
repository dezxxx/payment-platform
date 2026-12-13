package com.dezxxx.individuals.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.dezxxx.individuals.api.model.TokenResponseDto;
import com.dezxxx.individuals.integration.support.IntegrationTest;
import com.dezxxx.individuals.integration.support.StubPaymentService;
import com.dezxxx.individuals.integration.support.StubTransactionService.Received;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

@DisplayName("Deposit and withdrawal saga: transaction-service, then payment-service; the provider's id kept, the cancel on a refusal, PENDING on an unknown outcome")
class PaymentSagaIT extends IntegrationTest {

    private static final String TRANSACTIONS = "/api/v1/transactions";

    private static final String DEPOSIT_INIT = TRANSACTIONS + "/deposit/init";

    private static final String DEPOSIT_CONFIRM = TRANSACTIONS + "/deposit/confirm";

    private static final String WITHDRAWAL_CONFIRM = TRANSACTIONS + "/withdrawal/confirm";

    private static final String PASSWORD = "Str0ngPass!";

    private static final String OFFER_TOKEN = "payload.signature";

    private static final UUID WALLET_UID = UUID.fromString("3b0e6a0c-5f4e-4d1a-9a57-1c2b3d4e5f60");

    private static final UUID TRANSACTION_ID = UUID.fromString("7c9e6679-7425-40de-944b-e07fc1f90ae7");

    private static final UUID PAYMENT_KEY = UUID.fromString("0b6f4d2e-1c3a-4e5f-8a9b-0c1d2e3f4a5b");

    // 100.00 with a 2.50 fee: the provider charges the total, the method limits are compared with it
    private static final String DEPOSIT_TERMS = """
            {"amount":100.00,"fee":2.50,"total":102.50,"currencyCode":"UAH","expiresAt":"2026-12-08T12:05:00Z",\
            "offerToken":"%s"}""".formatted(OFFER_TOKEN);

    private static final String DEPOSIT_CONFIRMED = """
            {"transactionId":"%s","status":"PENDING","paymentKey":"%s","amount":102.50,"currencyCode":"UAH",\
            "paymentMethodId":"%s","country":"UKR"}""".formatted(TRANSACTION_ID, PAYMENT_KEY, StubPaymentService.CARD);

    private static final String WITHDRAWAL_CONFIRMED = """
            {"transactionId":"%s","status":"PENDING","paymentKey":"%s","amount":50.00,"currencyCode":"UAH"}"""
            .formatted(TRANSACTION_ID, PAYMENT_KEY);

    private static final String PROVIDER_PAYMENT_KEPT = """
            {"transactionId":"%s","providerPaymentId":"%s"}"""
            .formatted(TRANSACTION_ID, StubPaymentService.PROVIDER_PAYMENT_ID);

    private static final String PAYMENT_NEW = """
            {"paymentId":"5a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","paymentKey":"%s","type":"DEPOSIT","status":"NEW",\
            "amount":102.50,"currencyCode":"UAH","createdAt":"2026-12-08T10:00:00Z","updatedAt":"2026-12-08T10:00:00Z"}\
            """.formatted(PAYMENT_KEY);

    private static final String CANCELLED = """
            {"transactionId":"%s","status":"FAILED"}""".formatted(TRANSACTION_ID);

    private static final String COMPLETED = """
            {"transactionId":"%s","type":"deposit","status":"COMPLETED","walletUid":"%s","amount":102.50,\
            "createdAt":"2026-12-08T12:00:00Z"}""".formatted(TRANSACTION_ID, WALLET_UID);

    private static String accessToken;

    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void freshStubsAndUser() {
        TRANSACTION_SERVICE.reset();
        PAYMENT_SERVICE.reset();
        if (accessToken == null) {
            accessToken = register(freshEmail("it-saga")).getAccessToken();
        }
    }

    @Test
    @DisplayName("given the method fits the total, when initialising a deposit, then transaction-service gets the user's country and payment-service is asked for the wallet currency")
    void depositInitWithCountry() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/init", 200, DEPOSIT_TERMS);

        // when / then
        initDeposit()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.offerToken").isEqualTo(OFFER_TOKEN)
                .jsonPath("$.total").isEqualTo(102.5)
                .jsonPath("$.currencyCode").doesNotExist();

        // then
        assertThat(onlyTransactionCall().body()).contains("\"country\":\"UKR\"")
                .contains("\"paymentMethodId\":\"" + StubPaymentService.CARD + "\"");
        assertThat(PAYMENT_SERVICE.received().getFirst().uri()).contains("currency=UAH").contains("country=UKR");
    }

    @Test
    @DisplayName("given the amount fits the method but the total with the fee does not, when initialising a deposit, then 409 PAYMENT_METHOD_NOT_APPLICABLE")
    void totalOverTheLimit() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/init", 200, DEPOSIT_TERMS);
        PAYMENT_SERVICE.answerMethods("""
                [{"uid":"%s","code":"CARD","name":"Bank card","currencyCode":"UAH","minAmount":10.00,\
                "maxAmount":101.00}]""".formatted(StubPaymentService.CARD));

        // when / then
        initDeposit()
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.error").isEqualTo("PAYMENT_METHOD_NOT_APPLICABLE");
    }

    @Test
    @DisplayName("given the payment is created, when confirming a deposit, then 200 PENDING, payment-service got the key, the total, the method and the country, the provider's id is kept once, nothing is cancelled and the key never reaches the client")
    void depositPaymentCreated() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        TRANSACTION_SERVICE.answerPathEndingWith("/provider-payment", 200, PROVIDER_PAYMENT_KEPT);

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("PENDING")
                .jsonPath("$.paymentKey").doesNotExist();

        // then
        assertThat(PAYMENT_SERVICE.paymentsCreated()).singleElement().satisfies(call -> assertThat(call.body())
                .contains("\"paymentKey\":\"" + PAYMENT_KEY + "\"", "\"type\":\"DEPOSIT\"", "\"amount\":102.5",
                        "\"paymentMethodId\":\"" + StubPaymentService.CARD + "\"", "\"country\":\"UKR\"",
                        "\"userUid\":\"" + PERSON_SERVICE.userUid() + "\""));
        assertThat(providerPaymentCalls()).singleElement().satisfies(call -> {
            assertThat(call.userUid()).isEqualTo(PERSON_SERVICE.userUid().toString());
            assertThat(call.body()).contains("\"providerPaymentId\":\"" + StubPaymentService.PROVIDER_PAYMENT_ID + "\"");
        });
        assertThat(cancels()).isEmpty();
    }

    @Test
    @DisplayName("given transaction-service keeps another provider id (409 PROVIDER_PAYMENT_MISMATCH), when confirming a deposit, then still 200 PENDING and nothing is cancelled")
    void providerPaymentMismatchStillPending() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        TRANSACTION_SERVICE.answerProblemPathEndingWith("/provider-payment", 409, "PROVIDER_PAYMENT_MISMATCH");

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("PENDING");

        // then
        assertThat(providerPaymentCalls()).hasSize(1);
        assertThat(cancels()).isEmpty();
    }

    @Test
    @DisplayName("given the provider-payment call fails (500), when confirming a deposit, then still 200 PENDING: the outcome event fills the id")
    void providerPaymentFailureStillPending() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        TRANSACTION_SERVICE.answerProblemPathEndingWith("/provider-payment", 500, "INTERNAL_ERROR");

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("PENDING");

        // then
        assertThat(providerPaymentCalls()).hasSize(1);
        assertThat(cancels()).isEmpty();
    }

    @Test
    @DisplayName("given payment-service answers 202 with the payment NEW, when confirming a deposit, then 200 PENDING, nothing is cancelled and no provider id is kept")
    void paymentAcceptedStaysPending() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        PAYMENT_SERVICE.answerPayment(202, PAYMENT_NEW);

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("PENDING");

        // then
        assertThat(cancels()).isEmpty();
        assertThat(providerPaymentCalls()).isEmpty();
    }

    @Test
    @DisplayName("given payment-service answers 500, when confirming a deposit, then 200 PENDING and nothing is cancelled: the payment may exist")
    void paymentInternalErrorStaysPending() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        PAYMENT_SERVICE.answerPaymentProblem(500, "INTERNAL_ERROR");

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("PENDING");

        // then
        assertThat(cancels()).isEmpty();
    }

    @Test
    @DisplayName("given payment-service answers 503 PROVIDER_UNAVAILABLE (the provider was not reached), when confirming a deposit, then the transaction is cancelled once, 200 FAILED and the compensation is counted")
    void paymentUnavailableCancels() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        TRANSACTION_SERVICE.answerPathEndingWith("/cancel", 200, CANCELLED);
        PAYMENT_SERVICE.answerPaymentProblem(503, "PROVIDER_UNAVAILABLE");
        double doneBefore = counted("done");

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("FAILED");

        // then
        assertThat(cancels()).singleElement()
                .satisfies(call -> assertThat(call.userUid()).isEqualTo(PERSON_SERVICE.userUid().toString()));
        assertThat(counted("done")).isEqualTo(doneBefore + 1);
    }

    @Test
    @DisplayName("given payment-service does not answer in time, when confirming a deposit, then 200 PENDING and nothing is cancelled: the payment may exist")
    void paymentTooSlowStaysPending() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        PAYMENT_SERVICE.answerPaymentLate(Duration.ofMillis(1500));

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("PENDING");

        // then
        assertThat(cancels()).isEmpty();
    }

    @Test
    @DisplayName("given the outcome came first, when the cancel answers 409 TRANSACTION_NOT_CANCELLABLE, then the status is read and 200 with it")
    void outcomeBeforeCancel() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        TRANSACTION_SERVICE.answerProblemPathEndingWith("/cancel", 409, "TRANSACTION_NOT_CANCELLABLE");
        TRANSACTION_SERVICE.answerPathEndingWith("/status", 200, COMPLETED);
        PAYMENT_SERVICE.answerPaymentProblem(502, "PROVIDER_REJECTED");

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("given the cancel fails too, when confirming a deposit, then 503 PAYMENT_NOT_COMPENSATED and the failure is counted")
    void cancelFails() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200, DEPOSIT_CONFIRMED);
        TRANSACTION_SERVICE.answerProblemPathEndingWith("/cancel", 500, "INTERNAL_ERROR");
        PAYMENT_SERVICE.answerPaymentProblem(503, "PROVIDER_UNAVAILABLE");
        double failedBefore = counted("failed");

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isEqualTo(503)
                .expectBody()
                .jsonPath("$.error").isEqualTo("PAYMENT_NOT_COMPENSATED");

        // then
        assertThat(cancels()).hasSize(1);
        assertThat(counted("failed")).isEqualTo(failedBefore + 1);
    }

    @Test
    @DisplayName("given the client closes the connection while the payment is being created, when the provider refuses, then the withdrawal is still cancelled once and the compensation is counted")
    void clientLeavesStillCancelled() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/withdrawal/confirm", 200, WITHDRAWAL_CONFIRMED);
        TRANSACTION_SERVICE.answerPathEndingWith("/cancel", 200, CANCELLED);
        PAYMENT_SERVICE.answerPaymentProblemLate(502, "PROVIDER_REJECTED", Duration.ofMillis(800));
        double doneBefore = counted("done");
        client = client.mutate().responseTimeout(Duration.ofMillis(400)).build();

        // when
        assertThatThrownBy(() -> confirm(WITHDRAWAL_CONFIRM)).isInstanceOf(IllegalStateException.class);

        // then
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(cancels()).hasSize(1);
            assertThat(counted("done")).isEqualTo(doneBefore + 1);
        });
    }

    @Test
    @DisplayName("given a repeated confirm of a finished transaction, when confirming a deposit, then 200 with it and payment-service is not called")
    void finishedTransactionAsIs() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/deposit/confirm", 200,
                DEPOSIT_CONFIRMED.replace("PENDING", "COMPLETED"));

        // when / then
        confirm(DEPOSIT_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("COMPLETED");

        // then
        assertThat(PAYMENT_SERVICE.paymentsCreated()).isEmpty();
    }

    @Test
    @DisplayName("given a withdrawal, when confirming it, then the payout goes to payment-service as WITHDRAWAL with the amount and no method")
    void withdrawalPayout() {
        // given
        TRANSACTION_SERVICE.answerPathEndingWith("/withdrawal/confirm", 200, WITHDRAWAL_CONFIRMED);
        TRANSACTION_SERVICE.answerPathEndingWith("/provider-payment", 200, PROVIDER_PAYMENT_KEPT);

        // when / then
        confirm(WITHDRAWAL_CONFIRM)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("PENDING");

        // then
        assertThat(PAYMENT_SERVICE.paymentsCreated()).singleElement().satisfies(call -> assertThat(call.body())
                .contains("\"type\":\"WITHDRAWAL\"", "\"amount\":50.0")
                .doesNotContain("paymentMethodId"));
    }

    private WebTestClient.ResponseSpec initDeposit() {
        return authorized(client.post().uri(DEPOSIT_INIT))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"walletUid\":\"%s\",\"amount\":100.00,\"paymentMethodId\":\"%s\"}"
                        .formatted(WALLET_UID, StubPaymentService.CARD))
                .exchange();
    }

    private WebTestClient.ResponseSpec confirm(String uri) {
        return authorized(client.post().uri(uri))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"offerToken\":\"" + OFFER_TOKEN + "\"}")
                .exchange();
    }

    private static List<Received> cancels() {
        return TRANSACTION_SERVICE.received().stream()
                .filter(call -> call.uri().endsWith("/" + TRANSACTION_ID + "/cancel"))
                .toList();
    }

    private static List<Received> providerPaymentCalls() {
        return TRANSACTION_SERVICE.received().stream()
                .filter(call -> call.uri().endsWith("/" + TRANSACTION_ID + "/provider-payment"))
                .toList();
    }

    private static Received onlyTransactionCall() {
        assertThat(TRANSACTION_SERVICE.received()).hasSize(1);
        return TRANSACTION_SERVICE.received().getFirst();
    }

    // 0 before the first increment registers the counter
    private double counted(String result) {
        Counter counter = meterRegistry.find("individuals.payment.compensation").tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static <S extends WebTestClient.RequestHeadersSpec<?>> S authorized(S request) {
        request.header("Authorization", "Bearer " + accessToken);
        return request;
    }

    private TokenResponseDto register(String email) {
        TokenResponseDto tokens = client.post()
                .uri("/api/v1/auth/registration")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(registrationBody(email, PASSWORD, PASSWORD))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(TokenResponseDto.class)
                .returnResult()
                .getResponseBody();

        assertThat(tokens).isNotNull();
        return tokens;
    }
}
