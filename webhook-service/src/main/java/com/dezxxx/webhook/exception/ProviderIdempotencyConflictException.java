package com.dezxxx.webhook.exception;

import java.io.Serial;
import java.util.UUID;

// the provider already holds an operation under this externalId with other data, so it exists and is not a refusal
public class ProviderIdempotencyConflictException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public ProviderIdempotencyConflictException(UUID transactionId, String providerAnswer, Throwable cause) {
        super("The provider already has an operation for transaction " + transactionId + " with other data: "
                + providerAnswer, cause);
    }
}
