package com.dezxxx.payment.provider;

import java.util.UUID;

public record ProviderResult(Outcome outcome, UUID providerPaymentId) {

    public enum Outcome {
        ACCEPTED,
        REJECTED,
        // the provider was not reached or did not answer: it may still have created the operation
        UNKNOWN
    }

    public static ProviderResult accepted(UUID providerPaymentId) {
        return new ProviderResult(Outcome.ACCEPTED, providerPaymentId);
    }

    public static ProviderResult rejected() {
        return new ProviderResult(Outcome.REJECTED, null);
    }

    public static ProviderResult unknown() {
        return new ProviderResult(Outcome.UNKNOWN, null);
    }
}
