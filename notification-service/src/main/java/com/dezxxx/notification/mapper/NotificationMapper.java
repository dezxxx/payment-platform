package com.dezxxx.notification.mapper;

import com.dezxxx.notification.api.model.NotificationResponseDto;
import com.dezxxx.notification.entity.NotificationEntity;
import java.time.ZoneOffset;
import org.springframework.stereotype.Component;

@Component
public class NotificationMapper {

    public NotificationResponseDto toNotificationResponse(NotificationEntity notification) {
        return new NotificationResponseDto()
                .id(notification.getId())
                .subject(notification.getSubject())
                .message(notification.getMessage())
                .status(NotificationResponseDto.StatusEnum.fromValue(notification.getNotificationStatus().name()))
                .createdBy(notification.getCreatedBy())
                .createdAt(notification.getCreatedAt().atOffset(ZoneOffset.UTC))
                .modifiedAt(notification.getModifiedAt().atOffset(ZoneOffset.UTC));
    }
}
