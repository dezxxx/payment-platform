package com.dezxxx.notification.metrics;

import com.dezxxx.event.EventTopics;
import com.dezxxx.notification.repository.EmailOutboxRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

@Component
public class NotificationMetrics {

    private final MeterRegistry registry;

    public NotificationMetrics(MeterRegistry registry, EmailOutboxRepository emailOutboxRepository) {
        this.registry = registry;
        Gauge.builder("notification.email.unsent", emailOutboxRepository, EmailOutboxRepository::countUnsent)
                .description("Emails the mail server has not accepted yet")
                .register(registry);
        Gauge.builder("notification.email.failed", emailOutboxRepository, EmailOutboxRepository::countFailed)
                .description("Emails that are not tried again: the address is refused, or 24 hours have passed")
                .register(registry);
        deadLetterCounter(EventTopics.USER_REGISTERED);
        deadLetterCounter(EventTopics.TRANSACTION_STATUS_CHANGED);
    }

    public void deadLettered(String topic) {
        deadLetterCounter(topic).increment();
    }

    private Counter deadLetterCounter(String topic) {
        return Counter.builder("notification.events.dead.letter")
                .description("Events the service gave up on and published to the dead letter topic")
                .tag("topic", topic)
                .register(registry);
    }
}
