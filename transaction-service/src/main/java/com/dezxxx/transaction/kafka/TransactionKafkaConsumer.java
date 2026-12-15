package com.dezxxx.transaction.kafka;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.service.TransactionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class TransactionKafkaConsumer {

    private final TransactionService transactionService;

    @KafkaListener(topics = EventTopics.PAYMENT_STATUS_UPDATED)
    public void onPaymentStatusUpdated(PaymentStatusUpdated event) {
        log.info("PaymentStatusUpdated {} for transaction uid {}: {}", event.getEventId(), event.getTransactionUid(),
                event.getStatus());
        boolean succeeded = event.getStatus() == PaymentOutcome.SUCCESS;
        TransactionStatus outcome = succeeded ? TransactionStatus.COMPLETED : TransactionStatus.FAILED;
        String failureReason = succeeded ? null : event.getReason();
        transactionService.finishPayment(event.getTransactionUid(), outcome, failureReason,
                event.getExternalId());
    }
}
