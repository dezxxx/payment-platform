package com.dezxxx.transaction.entity.transaction;

import java.math.BigDecimal;
import java.util.UUID;

public record PendingTransaction(UUID uid,
                                 UUID userUid,
                                 TransactionPaymentType type,
                                 BigDecimal amount,
                                 String currencyCode,
                                 UUID paymentMethodId,
                                 String country) {
}
