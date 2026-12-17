package com.dezxxx.payment.provider;

import java.math.BigDecimal;
import java.util.UUID;

// providerMethod is the provider's name of the payment method; null for a payout, which has none
public record ProviderPaymentRequest(UUID transactionUid, BigDecimal amount, String currencyCode,
                                     String providerMethod) {
}
