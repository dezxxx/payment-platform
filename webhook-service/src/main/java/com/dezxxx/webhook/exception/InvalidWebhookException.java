package com.dezxxx.webhook.exception;

import java.io.Serial;

public class InvalidWebhookException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public InvalidWebhookException(String message) {
        super(message);
    }
}
