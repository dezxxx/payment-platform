package com.dezxxx.individuals.error;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "Request validation failed"),

    // never says which of the two was wrong, or anyone could probe registered emails
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Email or password is incorrect"),

    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "A valid access token is required"),

    REFRESH_TOKEN_INVALID(HttpStatus.UNAUTHORIZED, "Refresh token is expired or no longer valid"),

    ACCESS_DENIED(HttpStatus.FORBIDDEN, "Access is denied"),

    USER_ALREADY_EXISTS(HttpStatus.CONFLICT, "Email is already registered"),

    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),

    INSUFFICIENT_FUNDS(HttpStatus.BAD_REQUEST, "Not enough funds including the fee"),

    AMOUNT_TOO_SMALL(HttpStatus.BAD_REQUEST, "The amount is below the minimum conversion amount"),

    OFFER_TOKEN_INVALID(HttpStatus.BAD_REQUEST, "The offer token is invalid"),

    OFFER_EXPIRED(HttpStatus.BAD_REQUEST, "The offer token is expired"),

    WALLET_NOT_ACTIVE(HttpStatus.BAD_REQUEST, "The wallet is not active"),

    WALLET_TYPE_NOT_ACTIVE(HttpStatus.BAD_REQUEST, "The wallet type is archived or not active"),

    WALLET_NOT_FOUND(HttpStatus.NOT_FOUND, "Wallet not found"),

    WALLET_TYPE_NOT_FOUND(HttpStatus.NOT_FOUND, "Wallet type not found"),

    TRANSACTION_NOT_FOUND(HttpStatus.NOT_FOUND, "Transaction not found"),

    NOTIFICATION_NOT_FOUND(HttpStatus.NOT_FOUND, "Notification not found"),

    RATE_NOT_FOUND(HttpStatus.UNPROCESSABLE_CONTENT, "No valid rate for the currency pair"),

    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "HTTP method is not supported for this path"),

    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content type is not supported"),

    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error"),

    REGISTRATION_INCONSISTENT(HttpStatus.SERVICE_UNAVAILABLE,
            "Registration did not complete, please contact support"),

    PAYMENT_METHOD_NOT_APPLICABLE(HttpStatus.CONFLICT,
            "The payment method does not fit the currency, the country or the amount"),

    // transaction-service's answer to a cancel of a finished transaction; the saga reads the status instead,
    // the client never gets it
    TRANSACTION_NOT_CANCELLABLE(HttpStatus.CONFLICT, "The transaction is already finished"),

    // transaction-service keeps another provider id for the transaction; the saga logs it, the client never gets it
    PROVIDER_PAYMENT_MISMATCH(HttpStatus.CONFLICT, "The transaction keeps another id of the provider"),

    PAYMENT_NOT_COMPENSATED(HttpStatus.SERVICE_UNAVAILABLE,
            "The payment was not created and the transaction could not be cancelled"),

    DEPENDENCY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Dependency is not reachable");

    private final HttpStatus status;

    private final String defaultMessage;
}
