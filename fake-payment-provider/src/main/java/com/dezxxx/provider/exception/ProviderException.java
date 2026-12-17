package com.dezxxx.provider.exception;

import java.io.Serial;
import lombok.Getter;

@Getter
public class ProviderException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;

    public ProviderException(ErrorCode errorCode) {
        this(errorCode, errorCode.getDefaultMessage());
    }

    public ProviderException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public static ProviderException idempotencyConflict(String transactionUid) {
        return new ProviderException(ErrorCode.IDEMPOTENCY_CONFLICT,
                "transactionUid " + transactionUid + " is already used with other data");
    }
}
