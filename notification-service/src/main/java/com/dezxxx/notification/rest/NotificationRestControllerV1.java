package com.dezxxx.notification.rest;

import com.dezxxx.notification.api.NotificationsApi;
import com.dezxxx.notification.api.model.NotificationResponseDto;
import com.dezxxx.notification.api.model.UpdateNotificationStatusRequestDto;
import com.dezxxx.notification.service.NotificationService;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class NotificationRestControllerV1 implements NotificationsApi {

    private final NotificationService notificationService;

    @Override
    public ResponseEntity<List<NotificationResponseDto>> getNotifications(UUID userUid, Integer page, Integer size) {
        return ResponseEntity.ok(notificationService.getNotifications(userUid, page, size));
    }

    @Override
    public ResponseEntity<NotificationResponseDto> updateNotificationStatus(Long id, UUID xUserUid,
                                                                            UpdateNotificationStatusRequestDto request) {
        return ResponseEntity.ok(notificationService.markCompleted(id, xUserUid));
    }
}
