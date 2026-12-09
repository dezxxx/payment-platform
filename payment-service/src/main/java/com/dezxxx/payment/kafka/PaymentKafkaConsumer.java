package com.dezxxx.payment.kafka;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.payment.service.PaymentService;
import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

// the offset is committed only after the outcome is in the database; an error goes to KafkaConfig's error handler
@Component
@RequiredArgsConstructor
public class PaymentKafkaConsumer {

    private final PaymentService paymentService;

    @KafkaListener(topics = EventTopics.PAYMENT_STATUS_UPDATED)
    public void onPaymentStatusUpdated(PaymentStatusUpdated event) {
        paymentService.applyOutcome(event);
    }
}
