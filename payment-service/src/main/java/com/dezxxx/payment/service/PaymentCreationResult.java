package com.dezxxx.payment.service;

import com.dezxxx.payment.api.model.PaymentDto;

public record PaymentCreationResult(PaymentDto payment, Kind kind) {

    public enum Kind {
        CREATED,
        EXISTING,
        // the row stays NEW, the reconciliation asks again
        OUTCOME_UNKNOWN
    }
}
