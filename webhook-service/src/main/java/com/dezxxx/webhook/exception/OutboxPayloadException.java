package com.dezxxx.webhook.exception;

import java.io.Serial;

public class OutboxPayloadException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public OutboxPayloadException(String message, Throwable cause) {
        super(message, cause);
    }
}
