package com.dezxxx.notification.unit.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dezxxx.event.EventTopics;
import com.dezxxx.notification.metrics.NotificationMetrics;
import com.dezxxx.notification.repository.EmailOutboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NotificationMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final EmailOutboxRepository emailOutboxRepository = mock(EmailOutboxRepository.class);
    private final NotificationMetrics metrics = new NotificationMetrics(registry, emailOutboxRepository);

    @Test
    @DisplayName("Events that could not be processed are counted separately for each topic")
    void countsDeadLettersByTopic() {
        // when
        metrics.deadLettered(EventTopics.USER_REGISTERED);

        // then
        assertThat(deadLettersOf(EventTopics.USER_REGISTERED)).isEqualTo(1);
        assertThat(deadLettersOf(EventTopics.TRANSACTION_STATUS_CHANGED)).isZero();
    }

    @Test
    @DisplayName("Emails that wait and emails that will never be sent are shown separately")
    void showsUnsentAndFailedEmails() {
        // given
        when(emailOutboxRepository.countUnsent()).thenReturn(3L);
        when(emailOutboxRepository.countFailed()).thenReturn(2L);

        // when / then
        assertThat(registry.get("notification.email.unsent").gauge().value()).isEqualTo(3);
        assertThat(registry.get("notification.email.failed").gauge().value()).isEqualTo(2);
    }

    private double deadLettersOf(String topic) {
        return registry.get("notification.events.dead.letter").tag("topic", topic).counter().count();
    }
}
