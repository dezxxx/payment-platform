package com.dezxxx.provider.exception;

import java.io.Serial;

public class WebhookSignatureException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public WebhookSignatureException(String message, Throwable cause) {
        super(message, cause);
    }
}
