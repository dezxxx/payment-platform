package com.dezxxx.transaction.token;

import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

// currencyCode: the wallet's, for the payment of a deposit or a withdrawal;
// paymentMethodId and country: a deposit only, sealed as individuals-api sent them
public record OfferTerms(UUID requestId,
                         UUID userUid,
                         TransactionPaymentType type,
                         UUID walletUid,
                         UUID targetWalletUid,
                         BigDecimal amount,
                         BigDecimal fee,
                         BigDecimal rate,
                         BigDecimal targetAmount,
                         String currencyCode,
                         UUID paymentMethodId,
                         String country,
                         Instant expiresAt,
                         String traceparent) {
}
