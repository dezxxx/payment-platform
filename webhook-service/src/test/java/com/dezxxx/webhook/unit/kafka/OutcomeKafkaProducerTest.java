package com.dezxxx.webhook.unit.kafka;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.webhook.config.KafkaSendProperties;
import com.dezxxx.webhook.exception.OutcomeNotPublishedException;
import com.dezxxx.webhook.kafka.OutcomeKafkaProducer;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

@ExtendWith(MockitoExtension.class)
@DisplayName("OutcomeKafkaProducer: returns only after Kafka confirmed the event, otherwise OutcomeNotPublishedException")
class OutcomeKafkaProducerTest {

    private static final UUID PAYMENT_KEY = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");

    private static final PaymentStatusUpdated OUTCOME = PaymentStatusUpdated.newBuilder()
            .setEventId(UUID.randomUUID())
            .setPaymentKey(PAYMENT_KEY)
            .setStatus(PaymentOutcome.SUCCESS)
            .setOccurredAt(Instant.now())
            .build();

    @Mock
    private KafkaTemplate<Object, Object> kafkaTemplate;

    private OutcomeKafkaProducer producer;

    @BeforeEach
    void setUp() {
        producer = new OutcomeKafkaProducer(kafkaTemplate, new KafkaSendProperties(Duration.ofMillis(100), 4));
    }

    @Test
    @DisplayName("given Kafka confirms, when sending, then it returns normally, keyed by the paymentKey")
    void returnsAfterConfirmation() {
        // given
        when(kafkaTemplate.send(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY.toString(), OUTCOME))
                .thenReturn(CompletableFuture.completedFuture(null));

        // when, then
        assertThatCode(() -> producer.sendAndAwaitAck(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY, OUTCOME))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("given Kafka answers with an error, when sending, then OutcomeNotPublishedException")
    void failsWhenKafkaRefuses() {
        // given
        when(kafkaTemplate.send(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY.toString(), OUTCOME))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        // when, then
        assertThatThrownBy(() -> producer.sendAndAwaitAck(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY, OUTCOME))
                .isInstanceOf(OutcomeNotPublishedException.class)
                .hasMessageContaining(PAYMENT_KEY.toString());
    }

    @Test
    @DisplayName("given Kafka is silent longer than send-timeout, when sending, then OutcomeNotPublishedException")
    void failsWhenKafkaIsSilent() {
        // given
        when(kafkaTemplate.send(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY.toString(), OUTCOME))
                .thenReturn(new CompletableFuture<SendResult<Object, Object>>());

        // when, then
        assertThatThrownBy(() -> producer.sendAndAwaitAck(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY, OUTCOME))
                .isInstanceOf(OutcomeNotPublishedException.class);
    }

    @Test
    @DisplayName("given the send itself throws, when sending, then OutcomeNotPublishedException")
    void failsWhenSendThrows() {
        // given
        when(kafkaTemplate.send(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY.toString(), OUTCOME))
                .thenThrow(new KafkaException("no metadata"));

        // when, then
        assertThatThrownBy(() -> producer.sendAndAwaitAck(EventTopics.PAYMENT_STATUS_UPDATED, PAYMENT_KEY, OUTCOME))
                .isInstanceOf(OutcomeNotPublishedException.class);
    }
}
