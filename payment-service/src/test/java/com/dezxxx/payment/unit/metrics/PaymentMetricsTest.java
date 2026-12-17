package com.dezxxx.payment.unit.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.event.EventTopics;
import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.metrics.PaymentMetrics;
import com.dezxxx.payment.repository.PaymentRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentMetrics: the names the dashboard and the alerts read")
class PaymentMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentProperties properties;

    private PaymentMetrics metrics;

    @BeforeEach
    void setUp() {
        metrics = new PaymentMetrics(registry, paymentRepository, properties);
    }

    @Test
    @DisplayName("given nothing counted yet, when the service has just started, then the counters of the alerts are there with 0")
    void alertCountersStartAtZero() {
        // then
        assertThat(deadLetters()).isZero();
        assertThat(registry.get("payment.inconsistent").counter().count()).isZero();
        assertThat(rejectedChecks("DEPOSIT")).isZero();
        assertThat(rejectedChecks("WITHDRAWAL")).isZero();
    }

    @Test
    @DisplayName("given an event sent to the dead letters, when counting, then the counter registered at start grows to 1")
    void countsDeadLetters() {
        // when
        metrics.deadLettered(EventTopics.PAYMENT_STATUS_UPDATED);

        // then
        assertThat(deadLetters()).isEqualTo(1);
    }

    private double rejectedChecks(String type) {
        return registry.get("payment.reconcile").tag("type", type).tag("result", "rejected").counter().count();
    }

    private double deadLetters() {
        return registry.get("payment.events.dead.letter").tag("topic", EventTopics.PAYMENT_STATUS_UPDATED)
                .counter().count();
    }
}