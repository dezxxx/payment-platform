package com.dezxxx.individuals.mapper;

import com.dezxxx.individuals.api.model.NotificationResponseDto;
import org.springframework.stereotype.Component;

@Component
public class NotificationMapper {

    public NotificationResponseDto toNotificationResponse(
            com.dezxxx.notification.client.model.NotificationResponseDto notification) {
        return new NotificationResponseDto()
                .id(notification.getId())
                .subject(notification.getSubject())
                .message(notification.getMessage())
                .status(NotificationResponseDto.StatusEnum.fromValue(notification.getStatus().getValue()))
                .createdBy(notification.getCreatedBy())
                .createdAt(notification.getCreatedAt())
                .modifiedAt(notification.getModifiedAt());
    }
}
