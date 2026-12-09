package com.dezxxx.individuals.unit.gateway.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.config.PaymentServiceProperties;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.gateway.payment.PaymentClient;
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

    private static final UUID PAYMENT_KEY = UUID.fromString("0b6f4d2e-1c3a-4e5f-8a9b-0c1d2e3f4a5b");

    private static final String PAYMENT_JSON = """
            {"paymentId":"5a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","paymentKey":"%s","type":"DEPOSIT","status":"PENDING",\
            "amount":102.50,"currencyCode":"UAH","createdAt":"2026-12-08T10:00:00Z","updatedAt":"2026-12-08T10:00:00Z"}
            """.formatted(PAYMENT_KEY);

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
    @DisplayName("given the payment is created, when creating it, then POST /api/v1/payments and the payment comes back")
    void createsPayment() {
        // given
        AtomicReference<ClientRequest> sent = new AtomicReference<>();
        PaymentClient client = clientAnswering(sent, json(HttpStatus.CREATED, PAYMENT_JSON));

        // when / then
        StepVerifier.create(client.createPayment(deposit()))
                .assertNext(payment -> assertThat(payment.getStatus()).isEqualTo(PaymentStatusDto.PENDING))
                .verifyComplete();

        // then
        assertThat(sent.get().method()).isEqualTo(HttpMethod.POST);
        assertThat(sent.get().url().getPath()).isEqualTo("/api/v1/payments");
    }

    @Test
    @DisplayName("given 502 PROVIDER_REJECTED, when creating a payment, then DEPENDENCY_UNAVAILABLE: the payment is not created")
    void providerRejectedIsNotCreated() {
        // given
        PaymentClient client = clientAnswering(new AtomicReference<>(), problem(HttpStatus.BAD_GATEWAY,
                "PROVIDER_REJECTED"));

        // when / then
        StepVerifier.create(client.createPayment(deposit()))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode())
                        .isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE))
                .verify();
    }

    @Test
    @DisplayName("given 409 PAYMENT_METHOD_NOT_APPLICABLE, when creating a payment, then the same code")
    void methodNotApplicablePassesThrough() {
        // given
        PaymentClient client = clientAnswering(new AtomicReference<>(), problem(HttpStatus.CONFLICT,
                "PAYMENT_METHOD_NOT_APPLICABLE"));

        // when / then
        StepVerifier.create(client.createPayment(deposit()))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE))
                .verify();
    }

    @Test
    @DisplayName("given 409 PAYMENT_KEY_REUSED, when creating a payment, then INTERNAL_ERROR: our key went with other data")
    void keyReusedIsOurBug() {
        // given
        PaymentClient client = clientAnswering(new AtomicReference<>(), problem(HttpStatus.CONFLICT,
                "PAYMENT_KEY_REUSED"));

        // when / then
        StepVerifier.create(client.createPayment(deposit()))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode())
                        .isEqualTo(ErrorCode.INTERNAL_ERROR))
                .verify();
    }

    @Test
    @DisplayName("given payment-service is unreachable, when creating a payment, then DEPENDENCY_UNAVAILABLE")
    void unreachableIsUnavailable() {
        // given
        PaymentClient client = client(request -> Mono.error(new ConnectException("Connection refused")));

        // when / then
        StepVerifier.create(client.createPayment(deposit()))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode())
                        .isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE))
                .verify();
    }

    private static CreatePaymentRequestDto deposit() {
        return new CreatePaymentRequestDto()
                .paymentKey(PAYMENT_KEY)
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
