package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.EventTopics;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Sending events from the outbox to Kafka")
class OutboxPublishIT extends IntegrationTest {

    @Test
    @DisplayName("A saved notification is sent to Kafka as an event")
    void publishesAcceptedNotification() {
        // given
        UUID externalId = UUID.randomUUID();
        UUID transactionUid = UUID.randomUUID();
        sendSigned(WEBHOOK_PATH, notification(UUID.randomUUID(), externalId, transactionUid, "FAILED", "Card declined"))
                .expectStatus().isOk();

        // when
        ConsumerRecord<String, GenericRecord> message = firstMessage(EventTopics.PAYMENT_STATUS_UPDATED,
                transactionUid.toString());

        // then
        GenericRecord event = message.value();
        assertThat(event.get("transactionUid").toString()).isEqualTo(transactionUid.toString());
        assertThat(event.get("externalId").toString()).isEqualTo(externalId.toString());
        assertThat(event.get("status").toString()).isEqualTo("FAILED");
        assertThat(event.get("reason").toString()).isEqualTo("Card declined");
        assertThat(event.get("eventId").toString())
                .isEqualTo(jdbc.queryForObject("SELECT uid FROM outbox_events", UUID.class).toString());
        assertThat(message.headers().lastHeader("traceparent")).isNotNull();
        await().atMost(KAFKA_WAIT).until(() ->
                jdbc.queryForObject("SELECT sent_at IS NOT NULL FROM outbox_events", Boolean.class));
    }

    @Test
    @DisplayName("A payout notification becomes the same event as a payment one")
    void publishesPayoutNotification() {
        // given
        UUID externalId = UUID.randomUUID();
        UUID transactionUid = UUID.randomUUID();
        sendSigned(WEBHOOK_PATH, notification(UUID.randomUUID(), externalId, transactionUid, "SUCCESS", null)
                .replace("\"type\":\"PAYMENT\"", "\"type\":\"PAYOUT\"")).expectStatus().isOk();

        // when
        GenericRecord event = firstMessage(EventTopics.PAYMENT_STATUS_UPDATED, transactionUid.toString()).value();

        // then
        assertThat(jdbc.queryForObject("SELECT type FROM provider_callbacks", String.class)).isEqualTo("PAYOUT");
        assertThat(event.getSchema().getName()).isEqualTo("PaymentStatusUpdated");
        assertThat(event.get("transactionUid").toString()).isEqualTo(transactionUid.toString());
        assertThat(event.get("externalId").toString()).isEqualTo(externalId.toString());
        assertThat(event.get("status").toString()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("When Kafka is down, the event waits in the outbox and is sent after Kafka is back")
    void keepsRowWhileKafkaIsDown() {
        // given
        UUID transactionUid = UUID.randomUUID();
        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            sendSigned(WEBHOOK_PATH, notification(UUID.randomUUID(), UUID.randomUUID(), transactionUid, "SUCCESS", null))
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
        assertThat(firstMessage(EventTopics.PAYMENT_STATUS_UPDATED, transactionUid.toString()).value()
                .get("status").toString()).isEqualTo("SUCCESS");
        await().atMost(KAFKA_WAIT).until(() ->
                jdbc.queryForObject("SELECT sent_at IS NOT NULL FROM outbox_events", Boolean.class));
    }

    @Test
    @DisplayName("A broken event is set aside, the next one is sent")
    void setsUndecodableRowAsideAndGoesOn() {
        // given
        UUID brokenKey = UUID.randomUUID();
        UUID transactionUid = UUID.randomUUID();
        jdbc.update("INSERT INTO outbox_events (topic, event_key, payload, created_at)"
                + " VALUES (?, ?, '\\x010203', now() - interval '1 hour')", EventTopics.PAYMENT_STATUS_UPDATED,
                brokenKey.toString());

        // when
        sendSigned(WEBHOOK_PATH, notification(UUID.randomUUID(), UUID.randomUUID(), transactionUid, "SUCCESS", null))
                .expectStatus().isOk();

        // then
        assertThat(firstMessage(EventTopics.PAYMENT_STATUS_UPDATED, transactionUid.toString())).isNotNull();
        Map<String, Object> broken = jdbc.queryForMap("SELECT sent_at, failed_at, failure_reason FROM outbox_events"
                + " WHERE event_key = ?", brokenKey.toString());
        assertThat(broken.get("sent_at")).isNull();
        assertThat(broken.get("failed_at")).isNotNull();
        assertThat(broken.get("failure_reason")).isNotNull();
        assertThat(meterRegistry.get("outbox.failed").gauge().value()).isEqualTo(1);

        // and: support repairs the payload and clears the mark
        jdbc.update("UPDATE outbox_events SET failed_at = NULL, failure_reason = NULL, payload ="
                + " (SELECT payload FROM outbox_events WHERE event_key = ?) WHERE event_key = ?",
                transactionUid.toString(), brokenKey.toString());
        assertThat(firstMessage(EventTopics.PAYMENT_STATUS_UPDATED, brokenKey.toString())).isNotNull();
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
