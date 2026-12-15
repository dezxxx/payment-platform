package com.dezxxx.payment.provider;

import java.util.UUID;

public record ProviderResult(Outcome outcome, UUID externalId) {

    public enum Outcome {
        ACCEPTED,
        REJECTED,
        // no attempt was handled by the provider (connection refused, connect timeout, the breaker open, 401): this
        // call created nothing
        UNREACHED,
        // a request reached the provider but no result came back: it may have created the operation
        UNKNOWN
    }

    public static ProviderResult accepted(UUID externalId) {
        return new ProviderResult(Outcome.ACCEPTED, externalId);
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
