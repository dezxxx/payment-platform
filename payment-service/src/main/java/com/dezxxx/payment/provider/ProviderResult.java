package com.dezxxx.payment.provider;

import java.util.UUID;

public record ProviderResult(Outcome outcome, UUID externalId) {

    public enum Outcome {
        ACCEPTED,
        REJECTED,
        // this call created nothing
        UNREACHED,
        // the operation may exist at the provider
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
