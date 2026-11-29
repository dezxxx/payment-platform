package com.dezxxx.provider.exception;

import java.io.Serial;

public class SecretDecryptionException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public SecretDecryptionException(String message, Throwable cause) {
        super(message, cause);
    }
}
