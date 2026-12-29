package com.dezxxx.payment.provider;

import java.math.BigDecimal;
import java.util.UUID;

// providerMethod is null for a payout
public record ProviderPaymentRequest(UUID transactionUid, BigDecimal amount, String currencyCode,
                                     String providerMethod) {
}
