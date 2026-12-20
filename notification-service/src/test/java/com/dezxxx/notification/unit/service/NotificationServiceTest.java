package com.dezxxx.notification.unit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.event.TransactionFinalStatus;
import com.dezxxx.event.TransactionStatusChanged;
import com.dezxxx.event.TransactionType;
import com.dezxxx.event.UserRegistered;
import com.dezxxx.notification.api.model.NotificationResponseDto;
import com.dezxxx.notification.entity.NotificationEntity;
import com.dezxxx.notification.entity.NotificationStatus;
import com.dezxxx.notification.exception.ErrorCode;
import com.dezxxx.notification.exception.NotificationException;
import com.dezxxx.notification.mapper.NotificationMapper;
import com.dezxxx.notification.repository.EmailOutboxRepository;
import com.dezxxx.notification.repository.NotificationRepository;
import com.dezxxx.notification.service.NotificationService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

@ExtendWith(MockitoExtension.class)
class NotificationServiceTest {

    private static final UUID EVENT_ID = UUID.randomUUID();
    private static final UUID USER_UID = UUID.randomUUID();
    private static final String EMAIL = "anna@example.org";
    private static final Long NOTIFICATION_ID = 15L;

    @Mock
    private NotificationRepository notificationRepository;
    @Mock
    private EmailOutboxRepository emailOutboxRepository;

    private NotificationService notificationService;

    @BeforeEach
    void setUp() {
        notificationService = new NotificationService(notificationRepository, emailOutboxRepository,
                new NotificationMapper());
    }

    @Test
    @DisplayName("A new user gets a notification and a welcome email")
    void registrationCreatesNotificationAndEmail() {
        // given
        when(notificationRepository.insertIfEventIsNew(EVENT_ID, USER_UID, "Welcome!",
                "Your registration is complete", "SYSTEM")).thenReturn(1);

        // when
        notificationService.notifyAboutRegistration(userRegistered());

        // then
        verify(emailOutboxRepository).queueEmailOfEvent(EVENT_ID, EMAIL);
    }

    @Test
    @DisplayName("A registration event delivered twice does not send a second email")
    void repeatedRegistrationQueuesNoEmail() {
        // given
        when(notificationRepository.insertIfEventIsNew(any(), any(), any(), any(), any())).thenReturn(0);

        // when
        notificationService.notifyAboutRegistration(userRegistered());

        // then
        verifyNoInteractions(emailOutboxRepository);
    }

    @ParameterizedTest(name = "{0} {1}: {2}")
    @CsvSource(delimiter = '|', value = {
            "DEPOSIT    | COMPLETED | Wallet topped up     | Your deposit has been credited to your wallet",
            "DEPOSIT    | FAILED    | Deposit failed       | Your deposit was not completed, your wallet was not credited",
            "WITHDRAWAL | COMPLETED | Withdrawal completed | Your withdrawal has been completed",
            "WITHDRAWAL | FAILED    | Withdrawal failed    | Your withdrawal was not completed, the money is back in your wallet"
    })
    @DisplayName("The user reads what happened to the deposit or the withdrawal, no email is sent")
    void transactionCreatesNotificationWithoutEmail(TransactionType type, TransactionFinalStatus status,
                                                    String subject, String message) {
        // given
        TransactionStatusChanged event = TransactionStatusChanged.newBuilder()
                .setEventId(EVENT_ID)
                .setTransactionId(UUID.randomUUID())
                .setUserUid(USER_UID)
                .setType(type)
                .setStatus(status)
                .setOccurredAt(Instant.now())
                .build();

        // when
        notificationService.notifyAboutTransaction(event);

        // then
        verify(notificationRepository).insertIfEventIsNew(EVENT_ID, USER_UID, subject, message, "SYSTEM");
        verifyNoInteractions(emailOutboxRepository);
    }

    @Test
    @DisplayName("The user gets the requested page of their notifications")
    void returnsRequestedPage() {
        // given
        when(notificationRepository.findByUserUidOrderByCreatedAtDescIdDesc(USER_UID, PageRequest.of(2, 10)))
                .thenReturn(List.of(notificationWith(NotificationStatus.NEW)));

        // when
        List<NotificationResponseDto> notifications = notificationService.getNotifications(USER_UID, 2, 10);

        // then
        assertThat(notifications).extracting(NotificationResponseDto::getId).containsExactly(NOTIFICATION_ID);
    }

    @Test
    @DisplayName("A notification marked as read for the second time stays read, the user sees no error")
    void repeatedMarkReturnsNotification() {
        // given
        when(notificationRepository.markCompleted(eq(NOTIFICATION_ID), eq(USER_UID), any())).thenReturn(0);
        when(notificationRepository.findByIdAndUserUid(NOTIFICATION_ID, USER_UID))
                .thenReturn(Optional.of(notificationWith(NotificationStatus.COMPLETED)));

        // when
        NotificationResponseDto response = notificationService.markCompleted(NOTIFICATION_ID, USER_UID);

        // then
        assertThat(response.getStatus()).isEqualTo(NotificationResponseDto.StatusEnum.COMPLETED);
    }

    @Test
    @DisplayName("Another user's notification cannot be marked as read: it is not found")
    void foreignNotificationIsNotFound() {
        // given
        when(notificationRepository.findByIdAndUserUid(NOTIFICATION_ID, USER_UID)).thenReturn(Optional.empty());

        // when / then
        assertThatThrownBy(() -> notificationService.markCompleted(NOTIFICATION_ID, USER_UID))
                .isInstanceOfSatisfying(NotificationException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.NOTIFICATION_NOT_FOUND));
    }

    private static NotificationEntity notificationWith(NotificationStatus status) {
        NotificationEntity notification = new NotificationEntity();
        notification.setId(NOTIFICATION_ID);
        notification.setNotificationStatus(status);
        notification.setCreatedAt(Instant.now());
        notification.setModifiedAt(Instant.now());
        return notification;
    }

    private static UserRegistered userRegistered() {
        return UserRegistered.newBuilder()
                .setEventId(EVENT_ID)
                .setUserUid(USER_UID)
                .setEmail(EMAIL)
                .setOccurredAt(Instant.now())
                .build();
    }
}
