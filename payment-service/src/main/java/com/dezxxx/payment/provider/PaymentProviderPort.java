package com.dezxxx.payment.provider;

import com.dezxxx.payment.entity.PaymentStatus;
import java.util.Optional;
import java.util.UUID;

// the service sees the provider only through this port; a new provider is a new implementation
public interface PaymentProviderPort {

    ProviderResult createPayment(ProviderPaymentRequest request);

    ProviderResult createPayout(ProviderPaymentRequest request);

    // empty: no final status yet, or no answer
    Optional<PaymentStatus> findPaymentOutcome(UUID externalId);

    Optional<PaymentStatus> findPayoutOutcome(UUID externalId);
}
