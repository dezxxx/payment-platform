package com.dezxxx.notification.email;

import com.dezxxx.notification.config.EmailProperties;
import com.dezxxx.notification.entity.EmailOutboxEntity;
import com.dezxxx.notification.entity.NotificationEntity;
import com.dezxxx.notification.repository.EmailOutboxRepository;
import jakarta.mail.SendFailedException;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.MailSender;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Component
@RequiredArgsConstructor
public class EmailSender {

    private final EmailOutboxRepository emailOutboxRepository;
    private final MailSender mailSender;
    private final TransactionTemplate transactionTemplate;
    private final EmailProperties properties;

    // take the due emails from the queue, each in its own transaction

    @Scheduled(fixedDelayString = "${notification.email.send-interval}")
    public void sendDueEmails() {
        boolean emailFound;
        do {
            emailFound = Boolean.TRUE.equals(transactionTemplate.execute(status -> sendNextDueEmail()));
        } while (emailFound);
    }

    private boolean sendNextDueEmail() {
        Optional<EmailOutboxEntity> dueEmail = emailOutboxRepository.lockNextDue(Instant.now());
        dueEmail.ifPresent(this::send);
        return dueEmail.isPresent();
    }

    // send one email

    private void send(EmailOutboxEntity email) {
        NotificationEntity notification = email.getNotification();
        try {
            mailSender.send(toMailMessage(email));
            email.setSentAt(Instant.now());
            log.info("The email of event {} for {} is sent", notification.getEventId(), notification.getUserUid());
        } catch (MailException failure) {
            retryLaterOrGiveUp(email, failure);
        }
    }

    private SimpleMailMessage toMailMessage(EmailOutboxEntity email) {
        SimpleMailMessage mailMessage = new SimpleMailMessage();
        mailMessage.setFrom(properties.from());
        mailMessage.setTo(email.getRecipient());
        mailMessage.setSubject(email.getNotification().getSubject());
        mailMessage.setText(email.getNotification().getMessage());
        return mailMessage;
    }

    // not sent: try again later or give up

    private void retryLaterOrGiveUp(EmailOutboxEntity email, MailException failure) {
        NotificationEntity notification = email.getNotification();
        String reason = reasonWithoutAddress(failure);
        Instant now = Instant.now();
        boolean tooOld = notification.getCreatedAt().plus(properties.giveUpAfter()).isBefore(now);
        if (isRecipientRefused(failure) || tooOld) {
            email.setFailedAt(now);
            email.setFailureReason(reason);
            log.error("The email of event {} for {} is not sent and is not tried again: {}",
                    notification.getEventId(), notification.getUserUid(), reason);
        } else {
            email.setNextAttemptAt(now.plus(properties.retryInterval()));
            log.warn("The email of event {} for {} is not sent yet, next attempt at {}: {}",
                    notification.getEventId(), notification.getUserUid(), email.getNextAttemptAt(), reason);
        }
    }

    // find out why it was not sent

    // the exception's text contains the user's address, so only its type is taken
    private static String reasonWithoutAddress(MailException failure) {
        if (isRecipientRefused(failure)) {
            return "The recipient's address is refused";
        }
        return NestedExceptionUtils.getMostSpecificCause(mailServerFailure(failure)).getClass().getSimpleName();
    }

    private static boolean isRecipientRefused(MailException failure) {
        return failure instanceof MailParseException
                || mailServerFailure(failure) instanceof SendFailedException refusal
                && refusal.getInvalidAddresses() != null
                && refusal.getInvalidAddresses().length > 0;
    }

    private static Throwable mailServerFailure(MailException failure) {
        return failure instanceof MailSendException sending && sending.getMessageExceptions().length > 0
                ? sending.getMessageExceptions()[0]
                : failure;
    }
}
