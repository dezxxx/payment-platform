package com.dezxxx.provider.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "Request validation failed"),

    LIMIT_EXCEEDED(HttpStatus.BAD_REQUEST, "Amount is over the limit of the payment method"),

    IDEMPOTENCY_CONFLICT(HttpStatus.BAD_REQUEST, "The transactionUid is already used with other data"),

    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "Authentication is required"),

    FORBIDDEN(HttpStatus.FORBIDDEN, "Not allowed for this role"),

    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),

    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "HTTP method is not supported for this path"),

    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");

    private final HttpStatus status;

    private final String defaultMessage;
}
