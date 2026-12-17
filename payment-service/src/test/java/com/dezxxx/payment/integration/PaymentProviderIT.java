package com.dezxxx.payment.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.api.model.PaymentDto;
import com.dezxxx.payment.api.model.PaymentStatusDto;
import com.dezxxx.payment.integration.support.IntegrationTest;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.client.EntityExchangeResult;

@DisplayName("Payment creation → provider: the row before the call, the provider's answer after it")
class PaymentProviderIT extends IntegrationTest {

    private static final String SECOND_ATTEMPT = "second attempt";

    @Test
    @DisplayName("given the provider accepts, when creating a deposit, then 201 PENDING with the provider's id, one call with the key as transactionUid, Basic Auth and the method")
    void depositAccepted() {
        // given
        UUID transactionUid = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();
        double acceptedBefore = counted("payment.provider.calls", "type", "DEPOSIT", "result", "accepted");
        providerAnswers(TRANSACTIONS, created(externalId, transactionUid));

        // when
        PaymentDto payment = create(deposit(transactionUid, "1010.00"))
                .expectStatus().isCreated()
                .expectBody(PaymentDto.class)
                .returnResult()
                .getResponseBody();

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatusDto.PENDING);
        assertThat(payment.getTransactionUid()).isEqualTo(transactionUid);
        assertThat(paymentRow(transactionUid)).containsEntry("status", "PENDING")
                .containsEntry("external_id", externalId);
        List<LoggedRequest> calls = providerCalls(TRANSACTIONS, transactionUid);
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst().getHeader("Authorization")).isEqualTo(merchantBasicAuth());
        assertThat(calls.getFirst().getBodyAsString()).contains("\"transactionUid\":\"" + transactionUid + "\"",
                "\"amount\":1010.00", "\"currency\":\"UAH\"", "\"method\":\"CARD\"",
                "/api/v1/webhooks/fake-payment-provider");
        assertThat(counted("payment.provider.calls", "type", "DEPOSIT", "result", "accepted")).isEqualTo(acceptedBefore + 1);
    }

    @Test
    @DisplayName("given the provider accepts, when creating a withdrawal, then 201 and a payout without a method, with the notification address of webhook-service")
    void withdrawalAccepted() {
        // given
        UUID transactionUid = UUID.randomUUID();
        providerAnswers(PAYOUTS, created(UUID.randomUUID(), transactionUid));

        // when
        create(withdrawal(transactionUid, "500.00")).expectStatus().isCreated();

        // then
        List<LoggedRequest> calls = providerCalls(PAYOUTS, transactionUid);
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst().getBodyAsString()).doesNotContain("\"method\"")
                .contains("/api/v1/webhooks/fake-payment-provider");
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).isEmpty();
    }

    @Test
    @DisplayName("given a deposit above the CARD limit for UKR, when creating it, then 409 PAYMENT_METHOD_NOT_APPLICABLE, no row and no provider call")
    void depositAboveLimit() {
        // given
        UUID transactionUid = UUID.randomUUID();

        // when, then
        create(deposit(transactionUid, "6000.00"))
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.error").isEqualTo("PAYMENT_METHOD_NOT_APPLICABLE");
        assertThat(paymentRows(transactionUid)).isZero();
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).isEmpty();
    }

    @Test
    @DisplayName("given a deposit without a method, when creating it, then 400 VALIDATION_ERROR and no row")
    void depositWithoutMethod() {
        // given
        UUID transactionUid = UUID.randomUUID();
        CreatePaymentRequestDto request = deposit(transactionUid, "500.00").paymentMethodId(null);

        // when, then
        create(request)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR");
        assertThat(paymentRows(transactionUid)).isZero();
    }

    @Test
    @DisplayName("given the provider refuses with 400, when creating a deposit, then 502 PROVIDER_REJECTED, the row FAILED, one call")
    void providerRefuses() {
        // given
        UUID transactionUid = UUID.randomUUID();
        double rejectedBefore = counted("payment.provider.calls", "type", "DEPOSIT", "result", "rejected");
        providerAnswers(TRANSACTIONS, refused(400, "LIMIT_EXCEEDED"));

        // when, then
        create(deposit(transactionUid, "500.00"))
                .expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY)
                .expectBody()
                .jsonPath("$.error").isEqualTo("PROVIDER_REJECTED");
        assertThat(paymentRow(transactionUid)).containsEntry("status", "FAILED")
                .containsEntry("failure_reason", "PROVIDER_REJECTED");
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).hasSize(1);
        assertThat(counted("payment.provider.calls", "type", "DEPOSIT", "result", "rejected")).isEqualTo(rejectedBefore + 1);
    }

    @Test
    @DisplayName("given the provider answers 500 and then 201, when creating a deposit, then 201 PENDING after two calls with the same transactionUid")
    void serverErrorThenAccepted() {
        // given
        UUID transactionUid = UUID.randomUUID();
        double retriesBefore = counted("payment.provider.retry");
        PROVIDER.stubFor(post(urlEqualTo(TRANSACTIONS)).inScenario(transactionUid.toString())
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(500))
                .willSetStateTo(SECOND_ATTEMPT));
        PROVIDER.stubFor(post(urlEqualTo(TRANSACTIONS)).inScenario(transactionUid.toString())
                .whenScenarioStateIs(SECOND_ATTEMPT)
                .willReturn(created(UUID.randomUUID(), transactionUid)));

        // when, then
        create(deposit(transactionUid, "500.00")).expectStatus().isCreated();
        assertThat(paymentRow(transactionUid)).containsEntry("status", "PENDING");
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).hasSize(2);
        assertThat(counted("payment.provider.retry")).isEqualTo(retriesBefore + 1);
    }

    @Test
    @DisplayName("given the provider does not answer in time, when creating a deposit, then 202 with the payment NEW, two calls, the first check planned: a timeout is not a refusal")
    void providerSilent() {
        // given
        UUID transactionUid = UUID.randomUUID();
        providerAnswers(TRANSACTIONS, created(UUID.randomUUID(), transactionUid)
                .withFixedDelay(SLOWER_THAN_READ_TIMEOUT_MS));

        // when, then
        create(deposit(transactionUid, "500.00"))
                .expectStatus().isEqualTo(HttpStatus.ACCEPTED)
                .expectBody()
                .jsonPath("$.status").isEqualTo("NEW");
        assertThat(paymentRow(transactionUid)).containsEntry("status", "NEW")
                .containsEntry("failure_reason", null);
        assertThat(jdbc.queryForObject("SELECT next_check_at > now() FROM payments WHERE transaction_uid = ?",
                Boolean.class, transactionUid)).isTrue();
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).hasSize(2);
    }

    @Test
    @DisplayName("given an accepted deposit, when the same request comes again, then 200 with the same paymentId and no second provider call")
    void repeatReturnsStoredPayment() {
        // given
        UUID transactionUid = UUID.randomUUID();
        CreatePaymentRequestDto request = deposit(transactionUid, "500.00");
        providerAnswers(TRANSACTIONS, created(UUID.randomUUID(), transactionUid));
        PaymentDto first = create(request).expectStatus().isCreated()
                .expectBody(PaymentDto.class).returnResult().getResponseBody();

        // when
        PaymentDto repeat = create(request).expectStatus().isOk()
                .expectBody(PaymentDto.class).returnResult().getResponseBody();

        // then
        assertThat(repeat.getPaymentId()).isEqualTo(first.getPaymentId());
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).hasSize(1);
    }

    @Test
    @DisplayName("given a row left NEW, when the same request comes again, then 202 with the payment NEW and no provider call: only the reconciliation asks")
    void repeatOfNewWaitsForReconciliation() {
        // given
        UUID transactionUid = UUID.randomUUID();
        CreatePaymentRequestDto request = deposit(transactionUid, "500.00");
        insertNew(transactionUid, request.getUserUid(), "DEPOSIT", "500.00", CARD);

        // when
        PaymentDto payment = create(request).expectStatus().isAccepted()
                .expectBody(PaymentDto.class).returnResult().getResponseBody();

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatusDto.NEW);
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).isEmpty();
    }

    @Test
    @DisplayName("given an accepted deposit stored without the payer's country, when it is repeated without it, then 200 with the payment: the rules are for new payments only")
    void repeatIsFoundBeforeTheRules() {
        // given
        UUID transactionUid = UUID.randomUUID();
        CreatePaymentRequestDto request = deposit(transactionUid, "500.00");
        providerAnswers(TRANSACTIONS, created(UUID.randomUUID(), transactionUid));
        create(request).expectStatus().isCreated();

        // when, then
        create(request.country(null)).expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("PENDING");
    }

    @Test
    @DisplayName("given an accepted deposit, when its key comes with another amount, then 409 TRANSACTION_UID_REUSED and the payment is unchanged")
    void keyWithOtherAmount() {
        // given
        UUID transactionUid = UUID.randomUUID();
        CreatePaymentRequestDto request = deposit(transactionUid, "500.00");
        providerAnswers(TRANSACTIONS, created(UUID.randomUUID(), transactionUid));
        create(request).expectStatus().isCreated();

        // when, then
        create(request.amount(new BigDecimal("700.00")))
                .expectStatus().isEqualTo(HttpStatus.CONFLICT)
                .expectBody()
                .jsonPath("$.error").isEqualTo("TRANSACTION_UID_REUSED");
        assertThat(paymentRow(transactionUid)).containsEntry("status", "PENDING");
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).hasSize(1);
    }

    @Test
    @DisplayName("given two requests with one key at the same time, when both are handled, then one row and the same paymentId in both answers")
    void concurrentRequestsMakeOneRow() {
        // given
        UUID transactionUid = UUID.randomUUID();
        CreatePaymentRequestDto request = deposit(transactionUid, "500.00");
        providerAnswers(TRANSACTIONS, created(UUID.randomUUID(), transactionUid));

        // when
        CompletableFuture<EntityExchangeResult<PaymentDto>> first = CompletableFuture.supplyAsync(() -> send(request));
        CompletableFuture<EntityExchangeResult<PaymentDto>> second = CompletableFuture.supplyAsync(() -> send(request));

        // then
        EntityExchangeResult<PaymentDto> one = first.join();
        EntityExchangeResult<PaymentDto> other = second.join();
        assertThat(List.of(one.getStatus().value(), other.getStatus().value())).containsAnyOf(201).allMatch(
                status -> status == 201 || status == 200 || status == 202);
        assertThat(one.getResponseBody().getPaymentId()).isEqualTo(other.getResponseBody().getPaymentId());
        assertThat(paymentRows(transactionUid)).isEqualTo(1);
    }

    private EntityExchangeResult<PaymentDto> send(CreatePaymentRequestDto request) {
        return create(request).expectBody(PaymentDto.class).returnResult();
    }
}
