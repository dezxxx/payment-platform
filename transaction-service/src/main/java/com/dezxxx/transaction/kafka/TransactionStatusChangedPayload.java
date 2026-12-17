package com.dezxxx.transaction.kafka;

import java.time.Instant;
import java.util.UUID;

// the JSON in outbox_events.payload: the fields of TransactionStatusChanged except eventId, which is the row's uid
public record TransactionStatusChangedPayload(UUID transactionId, UUID userUid, String type, String status,
                                              String failureReason, Instant occurredAt) {
}
