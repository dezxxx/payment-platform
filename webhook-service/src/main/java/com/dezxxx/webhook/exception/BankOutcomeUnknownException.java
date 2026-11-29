package com.dezxxx.webhook.exception;

import java.io.Serial;
import java.util.UUID;

// the request may have reached the bank: timeout, broken connection or 5xx
public class BankOutcomeUnknownException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public BankOutcomeUnknownException(UUID transactionId, Throwable cause) {
        super("The bank's answer on transaction " + transactionId + " is unknown: " + cause.getMessage(), cause);
    }
}
