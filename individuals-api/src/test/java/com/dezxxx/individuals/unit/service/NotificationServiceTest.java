package com.dezxxx.individuals.unit.service;

import static com.dezxxx.individuals.unit.service.ServiceTokens.USER_UID;
import static com.dezxxx.individuals.unit.service.ServiceTokens.accessToken;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.individuals.api.model.NotificationResponseDto;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.gateway.notification.NotificationClient;
import com.dezxxx.individuals.mapper.NotificationMapper;
import com.dezxxx.individuals.service.NotificationService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("NotificationService")
class NotificationServiceTest {

    private static final OffsetDateTime CREATED_AT = OffsetDateTime.parse("2026-12-17T10:00:00Z");

    @Mock
    private NotificationClient notificationClient;

    private NotificationService notificationService;

    @BeforeEach
    void setUp() {
        notificationService = new NotificationService(notificationClient, new NotificationMapper());
    }

    @Test
    @DisplayName("The user reads their own notifications with every field notification-service gave")
    void returnsOwnNotifications() {
        // given
        when(notificationClient.getNotifications(USER_UID, 0, 20)).thenReturn(Mono.just(List.of(notification())));

        // when / then
        StepVerifier.create(notificationService.getNotifications(accessToken(), USER_UID, 0, 20))
                .assertNext(notifications -> assertThat(notifications).containsExactly(new NotificationResponseDto()
                        .id(15L)
                        .subject("Welcome!")
                        .message("Your registration is complete")
                        .status(NotificationResponseDto.StatusEnum.NEW)
                        .createdBy("SYSTEM")
                        .createdAt(CREATED_AT)
                        .modifiedAt(CREATED_AT)))
                .verifyComplete();
    }

    @Test
    @DisplayName("Another user's notifications are not found, notification-service is not asked")
    void foreignNotificationsAreNotFound() {
        // when / then
        StepVerifier.create(notificationService.getNotifications(accessToken(), UUID.randomUUID(), 0, 20))
                .expectErrorSatisfies(error ->
                        assertThat(((ApiException) error).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND))
                .verify();
        verifyNoInteractions(notificationClient);
    }

    @Test
    @DisplayName("A notification is marked as read for the user from the token, not for anyone else")
    void marksForTokenUser() {
        // given
        when(notificationClient.markCompleted(15L, USER_UID)).thenReturn(Mono.just(notification()
                .status(com.dezxxx.notification.client.model.NotificationResponseDto.StatusEnum.COMPLETED)));

        // when / then
        StepVerifier.create(notificationService.markCompleted(accessToken(), 15L))
                .assertNext(notification ->
                        assertThat(notification.getStatus()).isEqualTo(NotificationResponseDto.StatusEnum.COMPLETED))
                .verifyComplete();
    }

    private static com.dezxxx.notification.client.model.NotificationResponseDto notification() {
        return new com.dezxxx.notification.client.model.NotificationResponseDto()
                .id(15L)
                .subject("Welcome!")
                .message("Your registration is complete")
                .status(com.dezxxx.notification.client.model.NotificationResponseDto.StatusEnum.NEW)
                .createdBy("SYSTEM")
                .createdAt(CREATED_AT)
                .modifiedAt(CREATED_AT);
    }
}
