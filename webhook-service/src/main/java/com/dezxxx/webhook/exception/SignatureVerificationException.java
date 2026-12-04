package com.dezxxx.webhook.exception;

import java.io.Serial;

public class SignatureVerificationException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public SignatureVerificationException(String message, Throwable cause) {
        super(message, cause);
    }
}
