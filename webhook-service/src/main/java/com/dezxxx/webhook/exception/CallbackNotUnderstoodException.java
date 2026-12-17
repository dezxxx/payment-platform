package com.dezxxx.webhook.exception;

import com.dezxxx.webhook.entity.UnknownCallbackCause;
import java.io.Serial;
import lombok.Getter;

@Getter
public class CallbackNotUnderstoodException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final UnknownCallbackCause callbackCause;

    public CallbackNotUnderstoodException(UnknownCallbackCause callbackCause, String message) {
        super(message);
        this.callbackCause = callbackCause;
    }
}
