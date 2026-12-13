package com.dezxxx.payment.service;

import com.dezxxx.payment.api.model.PaymentDto;

public record PaymentCreationResult(PaymentDto payment, Kind kind) {

    public enum Kind {
        // this request wrote the row and the provider accepted it
        CREATED,
        // the payment existed before
        EXISTING,
        // the provider may have created it; the row stays NEW and the reconciliation asks again
        OUTCOME_UNKNOWN
    }
}
