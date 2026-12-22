package com.dezxxx.notification.service;

import com.dezxxx.event.TransactionStatusChanged;
import com.dezxxx.event.UserRegistered;
import com.dezxxx.notification.api.model.NotificationResponseDto;
import com.dezxxx.notification.exception.ErrorCode;
import com.dezxxx.notification.exception.NotificationException;
import com.dezxxx.notification.mapper.NotificationMapper;
import com.dezxxx.notification.repository.EmailOutboxRepository;
import com.dezxxx.notification.repository.NotificationRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

    private static final String CREATED_BY_SYSTEM = "SYSTEM";

    private final NotificationRepository notificationRepository;
    private final EmailOutboxRepository emailOutboxRepository;
    private final NotificationMapper notificationMapper;

    // create a notification from an event

    @Transactional
    public void notifyAboutRegistration(UserRegistered event) {
        boolean saved = saveIfEventIsNew(event.getEventId(), event.getUserUid(),
                NotificationText.REGISTRATION_COMPLETED);
        if (saved) {
            emailOutboxRepository.queueEmailOfEvent(event.getEventId(), event.getEmail());
        }
    }

    @Transactional
    public void notifyAboutTransaction(TransactionStatusChanged event) {
        saveIfEventIsNew(event.getEventId(), event.getUserUid(),
                NotificationText.ofTransaction(event.getType(), event.getStatus()));
    }

    private boolean saveIfEventIsNew(UUID eventId, UUID userUid, NotificationText text) {
        return notificationRepository.insertIfEventIsNew(eventId, userUid, text.getSubject(), text.getMessage(),
                CREATED_BY_SYSTEM) == 1;
    }

    // show the notifications to their owner

    @Transactional(readOnly = true)
    public List<NotificationResponseDto> getNotifications(UUID userUid, int page, int size) {
        return notificationRepository
                .findByUserUidOrderByCreatedAtDescIdDesc(userUid, PageRequest.of(page, size)).stream()
                .map(notificationMapper::toNotificationResponse)
                .toList();
    }

    @Transactional
    public NotificationResponseDto markCompleted(Long id, UUID userUid) {
        if (notificationRepository.markCompleted(id, userUid, Instant.now()) == 1) {
            log.info("Notification {} of {} is COMPLETED", id, userUid);
        }
        return notificationRepository.findByIdAndUserUid(id, userUid)
                .map(notificationMapper::toNotificationResponse)
                .orElseThrow(() -> new NotificationException(ErrorCode.NOTIFICATION_NOT_FOUND));
    }
}
