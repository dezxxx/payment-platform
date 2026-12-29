package com.dezxxx.individuals.gateway.payment;

import com.dezxxx.individuals.config.PaymentServiceProperties;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.individuals.util.GatewayErrors;
import com.dezxxx.payment.client.api.PaymentsApi;
import com.dezxxx.payment.client.model.CreatePaymentRequestDto;
import com.dezxxx.payment.client.model.PaymentDto;
import com.dezxxx.payment.client.model.PaymentMethodDto;
import com.dezxxx.payment.client.model.PaymentStatusDto;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentClient {

    private static final String PAYMENT_SERVICE = "payment-service";

    private static final Set<String> REFUSALS = Set.of("PAYMENT_METHOD_NOT_APPLICABLE", "PROVIDER_REJECTED",
            "PROVIDER_UNAVAILABLE");

    private final PaymentsApi paymentsApi;
    private final PaymentServiceProperties properties;
    private final AuthMetrics metrics;
    private final CircuitBreakerRegistry breakers;

    public Mono<List<PaymentMethodDto>> getPaymentMethods(String currencyCode, String countryAlpha3) {
        return guarded(Mono.defer(() -> paymentsApi.getPaymentMethods(currencyCode, countryAlpha3))
                .map(response -> GatewayErrors.bodyOf(response, PAYMENT_SERVICE))
                .flatMap(Flux::collectList));
    }

    public Mono<PaymentCreationResult> createPayment(CreatePaymentRequestDto request) {
        return withBreaker(Mono.defer(() -> paymentsApi.createPayment(Mono.just(request))))
                .map(response -> createdOrNot(response, request))
                .onErrorResume(WebClientResponseException.class, ex -> Mono.just(refusedOrUnknown(ex, request)))
                .onErrorResume(ex -> {
                    log.warn("No answer from payment-service for payment {}, its outcome is unknown: {}",
                            request.getTransactionUid(), ex.toString());
                    return Mono.just(PaymentCreationResult.outcomeUnknown());
                });
    }

    private <T> Mono<T> guarded(Mono<T> call) {
        return withBreaker(call)
                .onErrorMap(WebClientResponseException.class, PaymentClient::translate)
                .transform(GatewayErrors.transportFailures(PAYMENT_SERVICE, properties.baseUrl()));
    }

    private <T> Mono<T> withBreaker(Mono<T> call) {
        return metrics.timePaymentService(call)
                .transformDeferred(CircuitBreakerOperator.of(breakers.circuitBreaker(PAYMENT_SERVICE)));
    }

    // 202: the provider's answer is unknown; 200 with FAILED: a repeat of a refused payment
    private static PaymentCreationResult createdOrNot(ResponseEntity<PaymentDto> response,
                                                      CreatePaymentRequestDto request) {
        PaymentDto payment = response.getBody();
        if (response.getStatusCode() == HttpStatus.ACCEPTED || payment == null) {
            log.warn("payment-service answered {} for payment {}: the outcome is unknown",
                    response.getStatusCode().value(), request.getTransactionUid());
            return PaymentCreationResult.outcomeUnknown();
        }
        if (payment.getStatus() == PaymentStatusDto.FAILED) {
            log.info("Payment {} was refused before: {}", request.getTransactionUid(), payment.getFailureReason());
            return PaymentCreationResult.refused();
        }
        return PaymentCreationResult.created(payment);
    }

    // refused only with a known code, any other error may hide a created payment
    private static PaymentCreationResult refusedOrUnknown(WebClientResponseException ex,
                                                          CreatePaymentRequestDto request) {
        String error = GatewayErrors.errorCodeOf(ex);
        if (REFUSALS.contains(error)) {
            log.warn("payment-service refused payment {}: {} {}", request.getTransactionUid(),
                    ex.getStatusCode().value(), error);
            return PaymentCreationResult.refused();
        }
        log.error("payment-service answered {} to payment {}, its outcome is unknown: {}", ex.getStatusCode().value(),
                request.getTransactionUid(), ex.getResponseBodyAsString());
        return PaymentCreationResult.outcomeUnknown();
    }

    private static ApiException translate(WebClientResponseException ex) {
        String error = GatewayErrors.errorCodeOf(ex);
        if (ex.getStatusCode().is5xxServerError()) {
            log.warn("payment-service answered {} {}", ex.getStatusCode().value(), error);
            return new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (isMethodRefusal(error)) {
            log.info("payment-service refused with {}", error);
            return new ApiException(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE);
        }
        log.error("payment-service answered {} to our request: {}", ex.getStatusCode().value(),
                ex.getResponseBodyAsString());
        return new ApiException(ErrorCode.INTERNAL_ERROR);
    }

    private static boolean isMethodRefusal(String error) {
        return ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE.name().equals(error);
    }
}
