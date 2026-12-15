package com.dezxxx.transaction.unit.kafka;

import static org.mockito.Mockito.verify;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.kafka.TransactionKafkaConsumer;
import com.dezxxx.transaction.service.TransactionService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("TransactionKafkaConsumer")
class TransactionKafkaConsumerTest {

    private static final UUID TRANSACTION_UID = UUID.fromString("0b6f4d2e-1c3a-4e5f-8a9b-0c1d2e3f4a5b");

    private static final UUID EXTERNAL_ID = UUID.fromString("1d2e3f4a-5b6c-4d7e-8f9a-0b1c2d3e4f5a");

    @Mock
    private TransactionService transactionService;

    @InjectMocks
    private TransactionKafkaConsumer consumer;

    @Test
    @DisplayName("given a SUCCESS outcome, when it arrives, then its transaction is finished COMPLETED with the provider's id")
    void successCompletes() {
        // when
        consumer.onPaymentStatusUpdated(event(PaymentOutcome.SUCCESS, null));

        // then
        verify(transactionService).finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null,
                EXTERNAL_ID);
    }

    @Test
    @DisplayName("given a SUCCESS outcome with a comment of the provider, when it arrives, then it is not kept as a failure reason")
    void successKeepsNoFailureReason() {
        // when
        consumer.onPaymentStatusUpdated(event(PaymentOutcome.SUCCESS, "Approved"));

        // then
        verify(transactionService).finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null,
                EXTERNAL_ID);
    }

    @Test
    @DisplayName("given a FAILED outcome, when it arrives, then FAILED with the provider's reason")
    void failedFails() {
        // when
        consumer.onPaymentStatusUpdated(event(PaymentOutcome.FAILED, "Bank refused"));

        // then
        verify(transactionService).finishPayment(TRANSACTION_UID, TransactionStatus.FAILED, "Bank refused",
                EXTERNAL_ID);
    }

    private static PaymentStatusUpdated event(PaymentOutcome status, String reason) {
        return PaymentStatusUpdated.newBuilder()
                .setEventId(UUID.randomUUID())
                .setTransactionUid(TRANSACTION_UID)
                .setExternalId(EXTERNAL_ID)
                .setStatus(status)
                .setReason(reason)
                .setOccurredAt(Instant.parse("2026-12-08T10:00:00Z"))
                .build();
    }
}
