package com.dezxxx.payment.provider;

import java.util.UUID;

public record ProviderResult(Outcome outcome, UUID providerPaymentId) {

    public enum Outcome {
        ACCEPTED,
        REJECTED,
        // no attempt reached the provider (connection refused, connect timeout, the breaker open): nothing was created
        UNREACHED,
        // a request reached the provider but no result came back: it may have created the operation
        UNKNOWN
    }

    public static ProviderResult accepted(UUID providerPaymentId) {
        return new ProviderResult(Outcome.ACCEPTED, providerPaymentId);
    }

    public static ProviderResult rejected() {
        return new ProviderResult(Outcome.REJECTED, null);
    }

    public static ProviderResult unreached() {
        return new ProviderResult(Outcome.UNREACHED, null);
    }

    public static ProviderResult unknown() {
        return new ProviderResult(Outcome.UNKNOWN, null);
    }
}
