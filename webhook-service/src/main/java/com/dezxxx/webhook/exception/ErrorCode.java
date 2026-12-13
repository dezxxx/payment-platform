package com.dezxxx.webhook.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

// the provider reads only the status: 2xx ends its attempts, anything else is a failed attempt and a resend
@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    PROVIDER_NOT_FOUND(HttpStatus.NOT_FOUND, "No settings for this provider"),
    PAYLOAD_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "The body is larger than the limit"),
    SIGNATURE_INVALID(HttpStatus.UNAUTHORIZED, "The webhook signature is missing or does not match"),
    TIMESTAMP_OUT_OF_RANGE(HttpStatus.UNAUTHORIZED, "The webhook timestamp is outside the allowed window"),
    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "The request is not valid"),
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The record could not be stored, send the webhook again"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");

    private final HttpStatus status;

    private final String defaultMessage;
}
