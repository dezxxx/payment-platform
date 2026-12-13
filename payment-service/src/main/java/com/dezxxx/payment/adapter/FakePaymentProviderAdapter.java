package com.dezxxx.payment.adapter;

import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.metrics.PaymentMetrics;
import com.dezxxx.payment.provider.PaymentProviderPort;
import com.dezxxx.payment.provider.ProviderPaymentRequest;
import com.dezxxx.payment.provider.ProviderResult;
import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import com.dezxxx.provider.client.model.ErrorResponseDto;
import com.dezxxx.provider.client.model.PayoutDto;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.TransactionDto;
import com.dezxxx.provider.client.model.TransactionRequestDto;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

// the only class that knows the provider's classes; the merchant secret and the Authorization header are never logged
@Slf4j
@Component
@RequiredArgsConstructor
public class FakePaymentProviderAdapter implements PaymentProviderPort {

    static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";

    static final String NO_REASON_FROM_PROVIDER = "The provider gave no reason";

    private static final String PAYMENT_KEY = "payment_key";
    private static final String OUTCOME = "outcome";
    private static final String RESPONSE_CODE = "response_code";
    private static final int NO_RESPONSE = 0;

    private final TransactionsApi transactionsApi;
    private final PayoutsApi payoutsApi;
    private final CircuitBreaker providerCircuitBreaker;
    private final RetryTemplate providerRetryTemplate;
    private final PaymentProperties properties;
    private final PaymentMetrics metrics;

    @Override
    public ProviderResult createPayment(ProviderPaymentRequest request) {
        TransactionRequestDto body = new TransactionRequestDto(request.amount(), request.currencyCode(),
                TransactionRequestDto.MethodEnum.fromValue(request.providerMethod()),
                request.paymentKey().toString(), properties.notification().url());
        return call(request.paymentKey(),
                () -> providerPaymentIdOf(transactionsApi.createTransaction(body), TransactionDto::getId));
    }

    @Override
    public ProviderResult createPayout(ProviderPaymentRequest request) {
        PayoutRequestDto body = new PayoutRequestDto(request.amount(), request.currencyCode(),
                request.paymentKey().toString(), properties.notification().url());
        return call(request.paymentKey(),
                () -> providerPaymentIdOf(payoutsApi.createPayout(body), PayoutDto::getId));
    }

    // every attempt goes through the breaker and carries the same externalId, so a repeat never creates a second
    // operation at the provider. One attempt that reached the provider makes the whole call UNKNOWN, not UNREACHED
    private ProviderResult call(UUID paymentKey, Supplier<UUID> providerCall) {
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean reached = new AtomicBoolean();
        try {
            UUID providerPaymentId = providerRetryTemplate.invoke(() -> {
                if (attempts.getAndIncrement() > 0) {
                    metrics.providerRetried();
                }
                return attempt(providerCall, reached);
            });
            return ProviderResult.accepted(providerPaymentId);
        } catch (HttpClientErrorException ex) {
            return refusal(paymentKey, ex);
        } catch (CallNotPermittedException | HttpServerErrorException | ResourceAccessException ex) {
            return noResult(paymentKey, reached.get(), attempts.get(), ex);
        } catch (RestClientException ex) {
            // any other client error came with an answer (a body we cannot read, a redirect): the request was sent
            return noResult(paymentKey, true, attempts.get(), ex);
        }
    }

    private UUID attempt(Supplier<UUID> providerCall, AtomicBoolean reached) {
        try {
            return providerCircuitBreaker.executeSupplier(providerCall);
        } catch (HttpServerErrorException ex) {
            reached.set(true);
            throw ex;
        } catch (ResourceAccessException ex) {
            if (!isConnectionNotMade(ex)) {
                reached.set(true);
            }
            throw ex;
        }
    }

    private ProviderResult noResult(UUID paymentKey, boolean reached, int attempts, RuntimeException ex) {
        ProviderResult result = reached ? ProviderResult.unknown() : ProviderResult.unreached();
        int responseCode = ex instanceof HttpServerErrorException serverError
                ? serverError.getStatusCode().value()
                : NO_RESPONSE;
        warn(paymentKey, result.outcome(), responseCode)
                .log("No result from the provider after {} attempts: {}", attempts, ex.toString());
        return result;
    }

    // refused or timed out while connecting: the request was never sent. A read timeout is not here: the provider
    // got the request and may have created the operation
    private static boolean isConnectionNotMade(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }

    // a 4xx ends the payment, except IDEMPOTENCY_CONFLICT: the provider already holds this externalId with other
    // data, so the operation exists there and its outcome comes by the event
    private ProviderResult refusal(UUID paymentKey, HttpClientErrorException ex) {
        ErrorResponseDto error = ex.getResponseBodyAs(ErrorResponseDto.class);
        String reason = error == null ? NO_REASON_FROM_PROVIDER : error.getError() + ": " + error.getMessage();
        int responseCode = ex.getStatusCode().value();
        if (error != null && IDEMPOTENCY_CONFLICT.equals(error.getError())) {
            withFields(log.atError(), paymentKey, ProviderResult.Outcome.UNKNOWN, responseCode)
                    .log("The provider holds this externalId with other data: {}", reason);
            return ProviderResult.unknown();
        }
        if (responseCode == HttpStatus.UNAUTHORIZED.value()) {
            withFields(log.atError(), paymentKey, ProviderResult.Outcome.REJECTED, responseCode)
                    .log("The provider refused the merchant credentials: a setup error");
        } else {
            warn(paymentKey, ProviderResult.Outcome.REJECTED, responseCode)
                    .log("The provider refused the payment: {}", reason);
        }
        return ProviderResult.rejected();
    }

    private static LoggingEventBuilder warn(UUID paymentKey, ProviderResult.Outcome outcome, int responseCode) {
        return withFields(log.atWarn(), paymentKey, outcome, responseCode);
    }

    private static LoggingEventBuilder withFields(LoggingEventBuilder event, UUID paymentKey,
                                                  ProviderResult.Outcome outcome, int responseCode) {
        return event.addKeyValue(PAYMENT_KEY, paymentKey)
                .addKeyValue(OUTCOME, outcome)
                .addKeyValue(RESPONSE_CODE, responseCode);
    }

    private static <T> UUID providerPaymentIdOf(ResponseEntity<T> response, Function<T, UUID> idOf) {
        return Optional.ofNullable(response.getBody()).map(idOf).orElse(null);
    }
}
