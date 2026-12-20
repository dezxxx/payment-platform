package com.dezxxx.person.metrics;

import com.dezxxx.person.repository.IndividualRepository;
import com.dezxxx.person.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class RegistrationMetrics {

    private static final Duration CONFIRMATION_EXPECTED_WITHIN = Duration.ofMinutes(10);

    public RegistrationMetrics(MeterRegistry registry, IndividualRepository individualRepository,
                               OutboxEventRepository outboxEventRepository) {
        Gauge.builder("person.registration.unconfirmed", individualRepository, RegistrationMetrics::countOverdueConfirmations)
                .description("Active individuals whose registration has not been confirmed for over 10 minutes")
                .register(registry);
        Gauge.builder("outbox.unsent", outboxEventRepository, OutboxEventRepository::countUnsent)
                .description("Events in outbox_events not yet confirmed by Kafka")
                .register(registry);
        Gauge.builder("outbox.failed", outboxEventRepository, OutboxEventRepository::countFailed)
                .description("Events in outbox_events set aside: their payload cannot be read")
                .register(registry);
    }

    private static long countOverdueConfirmations(IndividualRepository individualRepository) {
        return individualRepository.countUnconfirmedCreatedBefore(Instant.now().minus(CONFIRMATION_EXPECTED_WITHIN));
    }
}
