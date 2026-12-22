package com.dezxxx.notification.kafka;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.TransactionStatusChanged;
import com.dezxxx.event.UserRegistered;
import com.dezxxx.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationKafkaConsumer {

    private final NotificationService notificationService;

    @KafkaListener(topics = EventTopics.USER_REGISTERED)
    public void onUserRegistered(UserRegistered event) {
        notificationService.notifyAboutRegistration(event);
        log.info("UserRegistered {} of {} is processed", event.getEventId(), event.getUserUid());
    }

    @KafkaListener(topics = EventTopics.TRANSACTION_STATUS_CHANGED)
    public void onTransactionStatusChanged(TransactionStatusChanged event) {
        notificationService.notifyAboutTransaction(event);
        log.info("TransactionStatusChanged {} of {} is processed: {} {}", event.getEventId(), event.getUserUid(),
                event.getType(), event.getStatus());
    }
}
