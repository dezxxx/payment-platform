package com.dezxxx.individuals.gateway.payment;

import com.dezxxx.individuals.config.PaymentServiceProperties;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.individuals.util.GatewayErrors;
import com.dezxxx.payment.client.api.PaymentsApi;
import com.dezxxx.payment.client.model.CreatePaymentRequestDto;
import com.dezxxx.payment.client.model.ErrorResponseDto;
import com.dezxxx.payment.client.model.PaymentDto;
import com.dezxxx.payment.client.model.PaymentMethodDto;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import java.util.List;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

// any failure of createPayment - a refusal, 5xx, no answer in time, the open breaker - means the payment was not
// created; the saga in TransactionService then cancels the transaction
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentClient {

    private static final String PAYMENT_SERVICE = "payment-service";

    private final PaymentsApi paymentsApi;
    private final PaymentServiceProperties properties;
    private final AuthMetrics metrics;
    private final CircuitBreakerRegistry breakers;

    public Mono<List<PaymentMethodDto>> getPaymentMethods(String currencyCode, String countryAlpha3) {
        return guarded(Mono.defer(() -> paymentsApi.getPaymentMethods(currencyCode, countryAlpha3))
                .map(PaymentClient::bodyOf)
                .flatMap(Flux::collectList));
    }

    public Mono<PaymentDto> createPayment(CreatePaymentRequestDto request) {
        return guarded(Mono.defer(() -> paymentsApi.createPayment(Mono.just(request))).map(PaymentClient::bodyOf));
    }

    private <T> Mono<T> guarded(Mono<T> call) {
        return metrics.timePaymentService(call)
                .transformDeferred(CircuitBreakerOperator.of(breakers.circuitBreaker(PAYMENT_SERVICE)))
                .onErrorMap(WebClientResponseException.class, PaymentClient::translate)
                .transform(GatewayErrors.transportFailures(PAYMENT_SERVICE, properties.baseUrl()));
    }

    private static <T> T bodyOf(ResponseEntity<T> response) {
        T body = response.getBody();
        if (body == null) {
            log.error("payment-service answered {} without a body", response.getStatusCode());
            throw new ApiException(ErrorCode.INTERNAL_ERROR);
        }
        return body;
    }

    // 502 PROVIDER_REJECTED and 503 PROVIDER_UNAVAILABLE are 5xx too: for the saga every 5xx is "not created";
    // a 409 PAYMENT_METHOD_NOT_APPLICABLE is the only refusal the user can act on
    private static ApiException translate(WebClientResponseException ex) {
        String error = errorOf(ex);
        if (ex.getStatusCode().is5xxServerError()) {
            log.warn("payment-service answered {} {}", ex.getStatusCode().value(), error);
            return new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE.name().equals(error)) {
            log.info("payment-service refused with {}", error);
            return new ApiException(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE);
        }
        // its body goes to the log only: it may name columns or constraints
        log.error("payment-service answered {} to our request: {}", ex.getStatusCode().value(),
                ex.getResponseBodyAsString());
        return new ApiException(ErrorCode.INTERNAL_ERROR);
    }

    private static String errorOf(WebClientResponseException ex) {
        try {
            ErrorResponseDto problem = ex.getResponseBodyAs(ErrorResponseDto.class);
            return problem == null ? null : problem.getError();
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
