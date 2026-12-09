package com.dezxxx.payment.provider;

// the service sees the provider only through this port; a new provider is a new implementation
public interface PaymentProviderPort {

    ProviderResult createPayment(ProviderPaymentRequest request);

    ProviderResult createPayout(ProviderPaymentRequest request);
}
