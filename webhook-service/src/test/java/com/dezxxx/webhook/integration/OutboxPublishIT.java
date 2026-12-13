package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.EventTopics;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.time.Duration;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("webhook-service → Kafka: the outbox row becomes PaymentStatusUpdated, sent_at only after the broker's ack")
class OutboxPublishIT extends IntegrationTest {

    @Test
    @DisplayName("given an accepted notification, when the publisher runs, then PaymentStatusUpdated keyed by the paymentKey with the provider's id, the outcome and the reason, a traceparent header, and sent_at set")
    void publishesAcceptedNotification() {
        // given
        UUID providerPaymentId = UUID.randomUUID();
        UUID paymentKey = UUID.randomUUID();
        sendSigned(WEBHOOK_PATH, notification(UUID.randomUUID(), providerPaymentId, paymentKey, "FAILED", "Card declined"))
                .expectStatus().isOk();

        // when
        ConsumerRecord<String, GenericRecord> message = firstMessage(EventTopics.PAYMENT_STATUS_UPDATED,
                paymentKey.toString());

        // then
        GenericRecord event = message.value();
        assertThat(event.get("paymentKey").toString()).isEqualTo(paymentKey.toString());
        assertThat(event.get("providerPaymentId").toString()).isEqualTo(providerPaymentId.toString());
        assertThat(event.get("status").toString()).isEqualTo("FAILED");
        assertThat(event.get("reason").toString()).isEqualTo("Card declined");
        assertThat(event.get("eventId")).isNotNull();
        assertThat(message.headers().lastHeader("traceparent")).isNotNull();
        await().atMost(KAFKA_WAIT).until(() ->
                jdbc.queryForObject("SELECT sent_at IS NOT NULL FROM outbox_events", Boolean.class));
    }

    @Test
    @DisplayName("given Kafka does not answer, when the publisher runs, then the row keeps sent_at NULL and outbox.unsent shows it; after Kafka is back the event goes out")
    void keepsRowWhileKafkaIsDown() {
        // given
        UUID paymentKey = UUID.randomUUID();
        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            sendSigned(WEBHOOK_PATH, notification(UUID.randomUUID(), UUID.randomUUID(), paymentKey, "SUCCESS", null))
                    .expectStatus().isOk();

            // when
            sleep(Duration.ofSeconds(5));

            // then
            assertThat(jdbc.queryForObject("SELECT sent_at IS NULL FROM outbox_events", Boolean.class)).isTrue();
            assertThat(meterRegistry.get("outbox.unsent").gauge().value()).isEqualTo(1);
        } finally {
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }

        // then
        assertThat(firstMessage(EventTopics.PAYMENT_STATUS_UPDATED, paymentKey.toString()).value()
                .get("status").toString()).isEqualTo("SUCCESS");
        await().atMost(KAFKA_WAIT).until(() ->
                jdbc.queryForObject("SELECT sent_at IS NOT NULL FROM outbox_events", Boolean.class));
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

}
