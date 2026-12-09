package com.dezxxx.payment.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "Request validation failed"),

    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "A valid service token is required"),

    ACCESS_DENIED(HttpStatus.FORBIDDEN, "Only a platform service may call this service"),

    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "No payment with this paymentKey"),

    PAYMENT_METHOD_NOT_APPLICABLE(HttpStatus.CONFLICT,
            "The payment method is off or does not fit the currency, the country or the amount"),

    PAYMENT_KEY_REUSED(HttpStatus.CONFLICT, "A payment with this paymentKey exists with other data"),

    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error"),

    PROVIDER_REJECTED(HttpStatus.BAD_GATEWAY, "The provider refused the payment"),

    PROVIDER_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The provider did not give a result");

    private final HttpStatus status;

    private final String defaultMessage;
}
