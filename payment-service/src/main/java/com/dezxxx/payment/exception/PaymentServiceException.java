package com.dezxxx.payment.exception;

import java.io.Serial;
import lombok.Getter;

@Getter
public class PaymentServiceException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;

    public PaymentServiceException(ErrorCode errorCode) {
        this(errorCode, errorCode.getDefaultMessage());
    }

    public PaymentServiceException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }
}
