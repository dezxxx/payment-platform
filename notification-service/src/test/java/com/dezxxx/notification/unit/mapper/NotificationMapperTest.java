package com.dezxxx.notification.unit.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.notification.api.model.NotificationResponseDto;
import com.dezxxx.notification.entity.NotificationEntity;
import com.dezxxx.notification.entity.NotificationStatus;
import com.dezxxx.notification.mapper.NotificationMapper;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NotificationMapperTest {

    private final NotificationMapper notificationMapper = new NotificationMapper();

    @Test
    @DisplayName("The user sees the text, the status and the times of the notification")
    void mapsEveryField() {
        // given
        NotificationEntity notification = new NotificationEntity();
        notification.setId(15L);
        notification.setSubject("Welcome!");
        notification.setMessage("Your registration is complete");
        notification.setNotificationStatus(NotificationStatus.COMPLETED);
        notification.setCreatedBy("SYSTEM");
        notification.setCreatedAt(Instant.parse("2026-12-17T10:00:00Z"));
        notification.setModifiedAt(Instant.parse("2026-12-17T11:00:00Z"));

        // when
        NotificationResponseDto response = notificationMapper.toNotificationResponse(notification);

        // then
        assertThat(response).isEqualTo(new NotificationResponseDto()
                .id(15L)
                .subject("Welcome!")
                .message("Your registration is complete")
                .status(NotificationResponseDto.StatusEnum.COMPLETED)
                .createdBy("SYSTEM")
                .createdAt(OffsetDateTime.parse("2026-12-17T10:00:00Z"))
                .modifiedAt(OffsetDateTime.parse("2026-12-17T11:00:00Z")));
    }
}
