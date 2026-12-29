package com.dezxxx.payment.provider;

import com.dezxxx.payment.entity.PaymentStatus;
import java.util.Optional;
import java.util.UUID;

public interface PaymentProviderPort {

    ProviderResult createPayment(ProviderPaymentRequest request);

    ProviderResult createPayout(ProviderPaymentRequest request);

    // empty: no final status yet, or no answer
    Optional<PaymentStatus> findPaymentOutcome(UUID externalId);

    Optional<PaymentStatus> findPayoutOutcome(UUID externalId);
}
