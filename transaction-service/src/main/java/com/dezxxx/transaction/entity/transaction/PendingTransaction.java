package com.dezxxx.transaction.entity.transaction;

import java.math.BigDecimal;
import java.util.UUID;

// a PENDING deposit or withdrawal with what the creation of its payment needs;
// amount is what the provider charges or pays out
public record PendingTransaction(UUID uid,
                                 UUID userUid,
                                 TransactionPaymentType type,
                                 BigDecimal amount,
                                 String currencyCode,
                                 UUID paymentMethodId,
                                 String country) {
}
