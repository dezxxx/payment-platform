package com.dezxxx.webhook.exception;

import java.io.Serial;
import java.util.UUID;

public class OutcomeNotPublishedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public OutcomeNotPublishedException(String topic, UUID transactionId, Throwable cause) {
        super("Kafka did not confirm the outcome of transaction " + transactionId + " in " + topic, cause);
    }
}
