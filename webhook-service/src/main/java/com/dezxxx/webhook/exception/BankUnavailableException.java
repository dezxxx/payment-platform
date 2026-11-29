package com.dezxxx.webhook.exception;

import java.io.Serial;
import java.util.UUID;

// the bank surely created nothing: it refused our credentials or did not accept the connection
public class BankUnavailableException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public BankUnavailableException(UUID transactionId, Throwable cause) {
        super("The bank did not take transaction " + transactionId + ": " + cause.getMessage(), cause);
    }
}
