package com.dezxxx.notification.unit.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dezxxx.notification.config.EmailProperties;
import com.dezxxx.notification.email.EmailSender;
import com.dezxxx.notification.entity.EmailOutboxEntity;
import com.dezxxx.notification.entity.NotificationEntity;
import com.dezxxx.notification.repository.EmailOutboxRepository;
import jakarta.mail.Address;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.MailSender;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
class EmailSenderTest {

    private static final EmailProperties PROPERTIES = new EmailProperties("no-reply@example.org",
            Duration.ofSeconds(1), Duration.ofMinutes(1), Duration.ofHours(24));

    private static final Address[] NONE = {};

    @Mock
    private EmailOutboxRepository emailOutboxRepository;
    @Mock
    private MailSender mailSender;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Captor
    private ArgumentCaptor<SimpleMailMessage> sentMessage;

    private EmailSender emailSender;

    @BeforeEach
    void setUp() {
        emailSender = new EmailSender(emailOutboxRepository, mailSender,
                new TransactionTemplate(transactionManager), PROPERTIES);
    }

    @Test
    @DisplayName("The user gets the text of the notification by email, once")
    void sendsNotificationText() {
        // given
        EmailOutboxEntity email = emailCreated(Instant.now());
        when(emailOutboxRepository.lockNextDue(any())).thenReturn(Optional.of(email)).thenReturn(Optional.empty());

        // when
        emailSender.sendDueEmails();

        // then
        verify(mailSender).send(sentMessage.capture());
        assertThat(sentMessage.getValue().getFrom()).isEqualTo("no-reply@example.org");
        assertThat(sentMessage.getValue().getTo()).containsExactly("anna@example.org");
        assertThat(sentMessage.getValue().getSubject()).isEqualTo("Welcome!");
        assertThat(sentMessage.getValue().getText()).isEqualTo("Your registration is complete");
        assertThat(email.getSentAt()).isNotNull();
        assertThat(email.getFailedAt()).isNull();
    }

    @Test
    @DisplayName("The mail server is down: the email is tried again in a minute")
    void retriesWhenMailServerIsDown() {
        // given
        EmailOutboxEntity email = emailCreated(Instant.now());
        when(emailOutboxRepository.lockNextDue(any())).thenReturn(Optional.of(email)).thenReturn(Optional.empty());
        doThrow(mailServerIsDown()).when(mailSender).send(any(SimpleMailMessage.class));

        // when
        emailSender.sendDueEmails();

        // then
        assertThat(email.getNextAttemptAt())
                .isCloseTo(Instant.now().plus(Duration.ofMinutes(1)), within(10, ChronoUnit.SECONDS));
        assertThat(email.getSentAt()).isNull();
        assertThat(email.getFailedAt()).isNull();
    }

    @Test
    @DisplayName("The mail server is down for over 24 hours: the email is left for support")
    void givesUpAfterADay() {
        // given
        EmailOutboxEntity email = emailCreated(Instant.now().minus(Duration.ofHours(25)));
        when(emailOutboxRepository.lockNextDue(any())).thenReturn(Optional.of(email)).thenReturn(Optional.empty());
        doThrow(mailServerIsDown()).when(mailSender).send(any(SimpleMailMessage.class));

        // when
        emailSender.sendDueEmails();

        // then
        assertThat(email.getFailedAt()).isNotNull();
        assertThat(email.getFailureReason()).isEqualTo("ConnectException");
        assertThat(email.getSentAt()).isNull();
    }

    @Test
    @DisplayName("The mail server says there is no such mailbox: the email is not tried again")
    void givesUpWhenMailboxDoesNotExist() throws AddressException {
        // given
        EmailOutboxEntity email = emailCreated(Instant.now());
        when(emailOutboxRepository.lockNextDue(any())).thenReturn(Optional.of(email)).thenReturn(Optional.empty());
        Address[] refused = {new InternetAddress("anna@example.org")};
        doThrow(sendFailed(refused, NONE)).when(mailSender).send(any(SimpleMailMessage.class));

        // when
        emailSender.sendDueEmails();

        // then
        assertThat(email.getFailedAt()).isNotNull();
        assertThat(email.getFailureReason()).isEqualTo("The recipient's address is refused");
    }

    @Test
    @DisplayName("The mailbox is busy for now: the email is tried again")
    void retriesWhenMailboxIsBusy() throws AddressException {
        // given
        EmailOutboxEntity email = emailCreated(Instant.now());
        when(emailOutboxRepository.lockNextDue(any())).thenReturn(Optional.of(email)).thenReturn(Optional.empty());
        Address[] notSent = {new InternetAddress("anna@example.org")};
        doThrow(sendFailed(NONE, notSent)).when(mailSender).send(any(SimpleMailMessage.class));

        // when
        emailSender.sendDueEmails();

        // then
        assertThat(email.getNextAttemptAt()).isAfter(Instant.now());
        assertThat(email.getFailedAt()).isNull();
    }

    @Test
    @DisplayName("A bad address is not tried again and does not hold the email of the next user")
    void badAddressDoesNotHoldOtherEmails() {
        // given
        EmailOutboxEntity badAddress = emailCreated(Instant.now());
        EmailOutboxEntity nextEmail = emailCreated(Instant.now());
        when(emailOutboxRepository.lockNextDue(any()))
                .thenReturn(Optional.of(badAddress))
                .thenReturn(Optional.of(nextEmail))
                .thenReturn(Optional.empty());
        doThrow(new MailParseException("malformed address")).doNothing()
                .when(mailSender).send(any(SimpleMailMessage.class));

        // when
        emailSender.sendDueEmails();

        // then
        assertThat(badAddress.getFailedAt()).isNotNull();
        assertThat(badAddress.getFailureReason()).isEqualTo("The recipient's address is refused");
        assertThat(badAddress.getSentAt()).isNull();
        assertThat(nextEmail.getSentAt()).isNotNull();
    }

    private static MailSendException mailServerIsDown() {
        return new MailSendException("Mail server connection failed", new ConnectException("Connection refused"));
    }

    private static MailSendException sendFailed(Address[] refused, Address[] notSent) {
        return new MailSendException(Map.of("email",
                new SendFailedException("Invalid Addresses", null, NONE, notSent, refused)));
    }

    private static EmailOutboxEntity emailCreated(Instant createdAt) {
        NotificationEntity notification = new NotificationEntity();
        notification.setEventId(UUID.randomUUID());
        notification.setUserUid(UUID.randomUUID());
        notification.setSubject("Welcome!");
        notification.setMessage("Your registration is complete");
        notification.setCreatedAt(createdAt);
        EmailOutboxEntity email = new EmailOutboxEntity();
        email.setNotification(notification);
        email.setRecipient("anna@example.org");
        return email;
    }
}
