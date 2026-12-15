package com.dezxxx.individuals.unit.gateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.config.PaymentServiceProperties;
import com.dezxxx.individuals.gateway.payment.PaymentClient;
import com.dezxxx.individuals.gateway.payment.PaymentCreationResult.Outcome;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.payment.client.api.PaymentsApi;
import com.dezxxx.payment.client.model.CreatePaymentRequestDto;
import com.dezxxx.payment.client.model.PaymentStatusDto;
import com.dezxxx.payment.client.model.PaymentTypeDto;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@DisplayName("PaymentClient")
class PaymentClientTest {

    private static final PaymentServiceProperties PROPERTIES =
            new PaymentServiceProperties("http://payment-service", Duration.ofSeconds(1), Duration.ofSeconds(8));

    private static final UUID TRANSACTION_UID = UUID.fromString("0b6f4d2e-1c3a-4e5f-8a9b-0c1d2e3f4a5b");

    private static final UUID EXTERNAL_ID = UUID.fromString("1d2e3f4a-5b6c-4d7e-8f9a-0b1c2d3e4f5a");

    private static final String PAYMENT_JSON = """
            {"paymentId":"5a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","transactionUid":"%s","type":"DEPOSIT","status":"%s",\
            "externalId":"%s","amount":102.50,"currencyCode":"UAH","createdAt":"2026-12-08T10:00:00Z",\
            "updatedAt":"2026-12-08T10:00:00Z"}
            """;

    @Test
    @DisplayName("given methods for UAH in UKR, when listing them, then GET carries the currency and the country and the list is collected")
    void listsMethods() {
        // given
        AtomicReference<ClientRequest> sent = new AtomicReference<>();
        PaymentClient client = clientAnswering(sent, json(HttpStatus.OK, """
                [{"uid":"00000000-0000-0000-0000-000000000002","code":"CARD","name":"Bank card","currencyCode":"UAH",\
                "minAmount":10.00,"maxAmount":5000.00}]"""));

        // when / then
        StepVerifier.create(client.getPaymentMethods("UAH", "UKR"))
                .assertNext(methods -> assertThat(methods).singleElement()
                        .satisfies(method -> assertThat(method.getCode()).isEqualTo("CARD")))
                .verifyComplete();

        // then
        assertThat(sent.get().method()).isEqualTo(HttpMethod.GET);
        assertThat(sent.get().url().getPath()).isEqualTo("/api/v1/payment-methods");
        assertThat(sent.get().url().getQuery()).contains("currency=UAH").contains("country=UKR");
    }

    @Test
    @DisplayName("given 201 with a PENDING payment, when creating it, then POST /api/v1/payments and CREATED with the payment")
    void createdPaymentIsCreated() {
        // given
        AtomicReference<ClientRequest> sent = new AtomicReference<>();
        PaymentClient client = clientAnswering(sent, json(HttpStatus.CREATED, payment("PENDING")));

        // when / then
        StepVerifier.create(client.createPayment(deposit()))
                .assertNext(result -> {
                    assertThat(result.outcome()).isEqualTo(Outcome.CREATED);
                    assertThat(result.payment().getStatus()).isEqualTo(PaymentStatusDto.PENDING);
                    assertThat(result.payment().getExternalId()).isEqualTo(EXTERNAL_ID);
                })
                .verifyComplete();

        // then
        assertThat(sent.get().method()).isEqualTo(HttpMethod.POST);
        assertThat(sent.get().url().getPath()).isEqualTo("/api/v1/payments");
    }

    @Test
    @DisplayName("given 202 with a NEW payment, when creating it, then OUTCOME_UNKNOWN: payment-service checks it later")
    void acceptedIsOutcomeUnknown() {
        // given / when / then
        assertOutcome(json(HttpStatus.ACCEPTED, payment("NEW")), Outcome.OUTCOME_UNKNOWN);
    }

    @Test
    @DisplayName("given 200 with a FAILED payment, a repeat of a refused one, when creating it, then REFUSED")
    void repeatOfFailedIsRefused() {
        // given / when / then
        assertOutcome(json(HttpStatus.OK, payment("FAILED")), Outcome.REFUSED);
    }

    @Test
    @DisplayName("given 502 PROVIDER_REJECTED, when creating a payment, then REFUSED: the provider said no")
    void providerRejectedIsRefused() {
        // given / when / then
        assertOutcome(problem(HttpStatus.BAD_GATEWAY, "PROVIDER_REJECTED"), Outcome.REFUSED);
    }

    @Test
    @DisplayName("given 503 PROVIDER_UNAVAILABLE, when creating a payment, then REFUSED: the provider was not reached, the payment is FAILED")
    void providerUnavailableIsRefused() {
        // given / when / then
        assertOutcome(problem(HttpStatus.SERVICE_UNAVAILABLE, "PROVIDER_UNAVAILABLE"), Outcome.REFUSED);
    }

    @Test
    @DisplayName("given 409 PAYMENT_METHOD_NOT_APPLICABLE, when creating a payment, then REFUSED")
    void methodNotApplicableIsRefused() {
        // given / when / then
        assertOutcome(problem(HttpStatus.CONFLICT, "PAYMENT_METHOD_NOT_APPLICABLE"), Outcome.REFUSED);
    }

    @Test
    @DisplayName("given 400 VALIDATION_ERROR, when creating a payment, then OUTCOME_UNKNOWN: the body is checked before the payment is looked for")
    void badRequestIsOutcomeUnknown() {
        // given / when / then
        assertOutcome(problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR"), Outcome.OUTCOME_UNKNOWN);
    }

    @Test
    @DisplayName("given 403 without a code, when creating a payment, then OUTCOME_UNKNOWN: payment-service did not look for the payment")
    void forbiddenIsOutcomeUnknown() {
        // given / when / then
        assertOutcome(ClientResponse.create(HttpStatus.FORBIDDEN).build(), Outcome.OUTCOME_UNKNOWN);
    }

    @Test
    @DisplayName("given 409 TRANSACTION_UID_REUSED, when creating a payment, then OUTCOME_UNKNOWN: a payment of our transaction exists")
    void keyReusedIsOutcomeUnknown() {
        // given / when / then
        assertOutcome(problem(HttpStatus.CONFLICT, "TRANSACTION_UID_REUSED"), Outcome.OUTCOME_UNKNOWN);
    }

    @Test
    @DisplayName("given 500 INTERNAL_ERROR, when creating a payment, then OUTCOME_UNKNOWN: it may come after the INSERT")
    void internalErrorIsOutcomeUnknown() {
        // given / when / then
        assertOutcome(problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR"), Outcome.OUTCOME_UNKNOWN);
    }

    @Test
    @DisplayName("given payment-service is unreachable, when creating a payment, then OUTCOME_UNKNOWN, never an error")
    void unreachableIsOutcomeUnknown() {
        // given
        PaymentClient client = client(request -> Mono.error(new ConnectException("Connection refused")));

        // when / then
        StepVerifier.create(client.createPayment(deposit()))
                .assertNext(result -> assertThat(result.outcome()).isEqualTo(Outcome.OUTCOME_UNKNOWN))
                .verifyComplete();
    }

    private static void assertOutcome(ClientResponse response, Outcome expected) {
        PaymentClient client = clientAnswering(new AtomicReference<>(), response);
        StepVerifier.create(client.createPayment(deposit()))
                .assertNext(result -> assertThat(result.outcome()).isEqualTo(expected))
                .verifyComplete();
    }

    private static String payment(String status) {
        return PAYMENT_JSON.formatted(TRANSACTION_UID, status, EXTERNAL_ID);
    }

    private static CreatePaymentRequestDto deposit() {
        return new CreatePaymentRequestDto()
                .transactionUid(TRANSACTION_UID)
                .userUid(UUID.randomUUID())
                .type(PaymentTypeDto.DEPOSIT)
                .amount(new BigDecimal("102.50"))
                .currencyCode("UAH")
                .paymentMethodId(UUID.fromString("00000000-0000-0000-0000-000000000002"))
                .country("UKR");
    }

    private static PaymentClient clientAnswering(AtomicReference<ClientRequest> sent, ClientResponse response) {
        return client(request -> {
            sent.set(request);
            return Mono.just(response);
        });
    }

    private static PaymentClient client(ExchangeFunction exchange) {
        WebClient webClient = WebClient.builder()
                .baseUrl(PROPERTIES.baseUrl())
                .exchangeFunction(exchange)
                .build();
        PaymentsApi paymentsApi = HttpServiceProxyFactory.builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(PaymentsApi.class);
        return new PaymentClient(paymentsApi, PROPERTIES, new AuthMetrics(new SimpleMeterRegistry()),
                CircuitBreakerRegistry.ofDefaults());
    }

    private static ClientResponse json(HttpStatus status, String body) {
        return ClientResponse.create(status)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(body)
                .build();
    }

    private static ClientResponse problem(HttpStatus status, String error) {
        return ClientResponse.create(status)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                .body("{\"status\":" + status.value() + ",\"error\":\"" + error + "\",\"details\":[]}")
                .build();
    }
}
