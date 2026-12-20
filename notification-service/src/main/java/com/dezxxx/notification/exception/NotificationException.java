package com.dezxxx.notification.exception;

import java.io.Serial;
import lombok.Getter;

@Getter
public class NotificationException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;

    public NotificationException(ErrorCode errorCode) {
        this(errorCode, errorCode.getDefaultMessage());
    }

    public NotificationException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }
}
