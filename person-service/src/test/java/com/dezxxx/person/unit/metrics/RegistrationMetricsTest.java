package com.dezxxx.person.unit.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dezxxx.person.metrics.RegistrationMetrics;
import com.dezxxx.person.repository.IndividualRepository;
import com.dezxxx.person.repository.OutboxEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("Metrics of registrations")
class RegistrationMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Mock
    private IndividualRepository individualRepository;

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @BeforeEach
    void setUp() {
        new RegistrationMetrics(registry, individualRepository, outboxEventRepository);
    }

    @Test
    @DisplayName("A registration without a confirmation for 10 minutes becomes visible to support")
    void showsOverdueConfirmations() {
        // given
        when(individualRepository.countUnconfirmedCreatedBefore(any())).thenReturn(2L);

        // when
        double unconfirmed = registry.get("person.registration.unconfirmed").gauge().value();

        // then
        assertThat(unconfirmed).isEqualTo(2);
        ArgumentCaptor<Instant> createdBefore = ArgumentCaptor.forClass(Instant.class);
        verify(individualRepository).countUnconfirmedCreatedBefore(createdBefore.capture());
        assertThat(createdBefore.getValue())
                .isCloseTo(Instant.now().minus(Duration.ofMinutes(10)), within(5, ChronoUnit.SECONDS));
    }

    @Test
    @DisplayName("Events that did not reach Kafka are visible, waiting and set aside ones apart")
    void showsUnsentAndFailedEvents() {
        // given
        when(outboxEventRepository.countUnsent()).thenReturn(3L);
        when(outboxEventRepository.countFailed()).thenReturn(1L);

        // when / then
        assertThat(registry.get("outbox.unsent").gauge().value()).isEqualTo(3);
        assertThat(registry.get("outbox.failed").gauge().value()).isEqualTo(1);
    }
}
