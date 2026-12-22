package com.dezxxx.notification.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.TransactionFinalStatus;
import com.dezxxx.event.TransactionStatusChanged;
import com.dezxxx.event.TransactionType;
import com.dezxxx.event.UserRegistered;
import com.dezxxx.notification.integration.support.IntegrationTest;
import com.dezxxx.notification.service.NotificationService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;

@DisplayName("Events from Kafka become notifications")
class NotificationEventsIT extends IntegrationTest {

    private static final String USER_REGISTERED_DLT = EventTopics.USER_REGISTERED + ".notification-service.dlt";

    @Autowired
    private KafkaTemplate<Object, Object> kafkaTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private NotificationService notificationService;

    @Test
    @DisplayName("A registration becomes a welcome notification and an email in the queue")
    void registrationBecomesNotificationAndEmail() {
        // given
        UserRegistered event = userRegistered(freshEmail("welcome"));

        // when
        kafkaTemplate.send(EventTopics.USER_REGISTERED, event.getUserUid().toString(), event);

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(rowsOf("notifications", "event_id", event.getEventId()))
                .isEqualTo(1));
        Map<String, Object> notification = jdbc.queryForMap(
                "select user_uid, subject, notification_status, created_by from notifications where event_id = ?",
                event.getEventId());
        assertThat(notification).containsEntry("user_uid", event.getUserUid())
                .containsEntry("subject", "Welcome!")
                .containsEntry("notification_status", "NEW")
                .containsEntry("created_by", "SYSTEM");
        assertThat(rowsOf("email_outbox", "notification_id", notificationIdOf(event.getEventId()))).isEqualTo(1);
    }

    @Test
    @DisplayName("A registration event delivered twice gives one notification and one email")
    void repeatedRegistrationIsStoredOnce() {
        // given
        UserRegistered event = userRegistered(freshEmail("twice"));

        // when
        kafkaTemplate.send(EventTopics.USER_REGISTERED, event.getUserUid().toString(), event);
        kafkaTemplate.send(EventTopics.USER_REGISTERED, event.getUserUid().toString(), event);
        UserRegistered marker = userRegistered(freshEmail("marker"));
        kafkaTemplate.send(EventTopics.USER_REGISTERED, event.getUserUid().toString(), marker);

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(rowsOf("notifications", "event_id", marker.getEventId()))
                .isEqualTo(1));
        assertThat(rowsOf("notifications", "event_id", event.getEventId())).isEqualTo(1);
        assertThat(rowsOf("email_outbox", "notification_id", notificationIdOf(event.getEventId()))).isEqualTo(1);
    }

    @Test
    @DisplayName("A finished deposit becomes a notification without an email")
    void depositBecomesNotificationWithoutEmail() {
        // given
        TransactionStatusChanged event = transactionStatusChanged(UUID.randomUUID(), TransactionType.DEPOSIT,
                TransactionFinalStatus.FAILED, "PROVIDER_REJECTED");

        // when
        kafkaTemplate.send(EventTopics.TRANSACTION_STATUS_CHANGED, event.getUserUid().toString(), event);

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(rowsOf("notifications", "event_id", event.getEventId()))
                .isEqualTo(1));
        Map<String, Object> notification = jdbc.queryForMap(
                "select subject, message from notifications where event_id = ?", event.getEventId());
        assertThat(notification).containsEntry("subject", "Deposit failed");
        assertThat(notification.get("message").toString()).doesNotContain("PROVIDER_REJECTED");
        assertThat(rowsOf("email_outbox", "notification_id", notificationIdOf(event.getEventId()))).isZero();
    }

    @Test
    @DisplayName("A completed deposit and a refused withdrawal are both in the user's list, no emails are sent")
    void depositAndWithdrawalAreListed() {
        // given
        UUID userUid = UUID.randomUUID();
        TransactionStatusChanged deposit = transactionStatusChanged(userUid, TransactionType.DEPOSIT,
                TransactionFinalStatus.COMPLETED, null);
        TransactionStatusChanged withdrawal = transactionStatusChanged(userUid, TransactionType.WITHDRAWAL,
                TransactionFinalStatus.FAILED, "PROVIDER_REJECTED");

        // when
        kafkaTemplate.send(EventTopics.TRANSACTION_STATUS_CHANGED, userUid.toString(), deposit);
        kafkaTemplate.send(EventTopics.TRANSACTION_STATUS_CHANGED, userUid.toString(), withdrawal);

        // then
        await().atMost(WAIT).untilAsserted(() ->
                assertThat(rowsOf("notifications", "user_uid", userUid)).isEqualTo(2));
        client.get().uri("/api/v1/notifications/{userUid}", userUid).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[0].subject").isEqualTo("Withdrawal failed")
                .jsonPath("$[1].subject").isEqualTo("Wallet topped up");
        assertThat(rowsOf("email_outbox", "notification_id", notificationIdOf(deposit.getEventId()))).isZero();
        assertThat(rowsOf("email_outbox", "notification_id", notificationIdOf(withdrawal.getEventId()))).isZero();
    }

    @Test
    @DisplayName("One registration event processed by two instances at the same moment gives one notification and one email")
    void simultaneousRegistrationIsStoredOnce() throws Exception {
        // given
        UserRegistered event = userRegistered(freshEmail("together"));
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<Void> delivery = () -> {
            together.await();
            notificationService.notifyAboutRegistration(event);
            return null;
        };

        // when
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (Future<Void> processed : threads.invokeAll(List.of(delivery, delivery))) {
                processed.get();
            }
        }

        // then
        assertThat(rowsOf("notifications", "event_id", event.getEventId())).isEqualTo(1);
        assertThat(rowsOf("email_outbox", "notification_id", notificationIdOf(event.getEventId()))).isEqualTo(1);
    }

    @Test
    @DisplayName("An event that cannot be read goes to the dead letters at once and is counted")
    void unreadableEventGoesToDeadLetters() {
        // given
        String key = UUID.randomUUID().toString();
        double before = deadLetters();

        // when
        try (KafkaProducer<String, byte[]> producer = rawProducer()) {
            producer.send(new ProducerRecord<>(EventTopics.USER_REGISTERED, key, new byte[] {0, 1, 2, 3}));
        }

        // then
        assertThat(firstDeadLetter(key)).isNotNull();
        await().atMost(WAIT).untilAsserted(() -> assertThat(deadLetters()).isEqualTo(before + 1));
    }

    private double deadLetters() {
        return meterRegistry.get("notification.events.dead.letter")
                .tag("topic", EventTopics.USER_REGISTERED).counter().count();
    }

    private ConsumerRecord<String, byte[]> firstDeadLetter(String key) {
        List<ConsumerRecord<String, byte[]>> found = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class))) {
            consumer.subscribe(List.of(USER_REGISTERED_DLT));
            await().atMost(WAIT).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(message -> {
                    if (key.equals(message.key())) {
                        found.add(message);
                    }
                });
                return !found.isEmpty();
            });
        }
        return found.getFirst();
    }

    private static KafkaProducer<String, byte[]> rawProducer() {
        return new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class));
    }

    private static TransactionStatusChanged transactionStatusChanged(UUID userUid, TransactionType type,
                                                                     TransactionFinalStatus status, String failureReason) {
        return TransactionStatusChanged.newBuilder()
                .setEventId(UUID.randomUUID())
                .setTransactionId(UUID.randomUUID())
                .setUserUid(userUid)
                .setType(type)
                .setStatus(status)
                .setFailureReason(failureReason)
                .setOccurredAt(Instant.now())
                .build();
    }

    private static UserRegistered userRegistered(String email) {
        return UserRegistered.newBuilder()
                .setEventId(UUID.randomUUID())
                .setUserUid(UUID.randomUUID())
                .setEmail(email)
                .setOccurredAt(Instant.now())
                .build();
    }
}
