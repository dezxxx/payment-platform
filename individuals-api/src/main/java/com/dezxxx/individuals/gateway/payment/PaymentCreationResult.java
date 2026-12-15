package com.dezxxx.individuals.gateway.payment;

import com.dezxxx.payment.client.model.PaymentDto;

// what the saga does next: CREATED keeps the provider's id, or completes the transaction when the payment is already
// SUCCESS; REFUSED cancels the transaction; OUTCOME_UNKNOWN leaves it PENDING for the event or the recovery
public record PaymentCreationResult(Outcome outcome, PaymentDto payment) {

    public enum Outcome {
        CREATED,
        REFUSED,
        OUTCOME_UNKNOWN
    }

    public static PaymentCreationResult created(PaymentDto payment) {
        return new PaymentCreationResult(Outcome.CREATED, payment);
    }

    public static PaymentCreationResult refused() {
        return new PaymentCreationResult(Outcome.REFUSED, null);
    }

    public static PaymentCreationResult outcomeUnknown() {
        return new PaymentCreationResult(Outcome.OUTCOME_UNKNOWN, null);
    }
}
