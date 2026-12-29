package com.dezxxx.transaction.kafka;

import java.time.Instant;
import java.util.UUID;

public record TransactionStatusChangedPayload(UUID transactionId, UUID userUid, String type, String status,
                                              String failureReason, Instant occurredAt) {
}
