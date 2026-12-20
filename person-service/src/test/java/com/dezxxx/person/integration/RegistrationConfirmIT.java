package com.dezxxx.person.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.EventTopics;
import com.dezxxx.person.api.model.IndividualResponseDto;
import com.dezxxx.person.entity.IndividualEntity;
import com.dezxxx.person.integration.support.IntegrationTest;
import com.dezxxx.person.repository.IndividualRepository;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

@DisplayName("Confirming a registration and sending the event about it")
@AutoConfigureTracing
@TestPropertySource(properties = {"person.outbox.send-timeout=3s",
        "spring.kafka.producer.properties.max.block.ms=3000"})
class RegistrationConfirmIT extends IntegrationTest {

    private static final Duration KAFKA_WAIT = Duration.ofSeconds(30);

    @Autowired
    private KafkaProperties kafkaProperties;

    @Autowired
    private IndividualRepository individualRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    @DisplayName("A confirmed registration reaches Kafka as one event with the email of the user")
    void sendsEventAfterConfirmation() {
        // given
        String email = freshEmail("confirm");
        UUID userUid = createIndividual(email).getId();

        // when
        HttpStatusCode status = confirm(userUid);

        // then
        assertThat(status.value()).isEqualTo(204);
        ConsumerRecord<String, GenericRecord> message = firstMessage(userUid);
        assertThat(message.value().get("eventId").toString()).isEqualTo(eventOf(userUid).get("uid").toString());
        assertThat(message.value().get("userUid").toString()).isEqualTo(userUid.toString());
        assertThat(message.value().get("email").toString()).isEqualTo(email);
        assertThat(message.headers().lastHeader("traceparent")).isNotNull();
        awaitSent(userUid);
    }

    @Test
    @DisplayName("A registration that is not confirmed yet sends nothing")
    void keepsSilentBeforeConfirmation() {
        // when
        UUID userUid = createIndividual(freshEmail("unconfirmed")).getId();

        // then
        assertThat(isConfirmed(userUid)).isFalse();
        assertThat(eventsOf(userUid)).isZero();
    }

    @Test
    @DisplayName("A confirmation repeated after a lost answer leaves one event")
    void repeatLeavesOneEvent() {
        // given
        UUID userUid = createIndividual(freshEmail("repeat")).getId();
        confirm(userUid);
        Object eventId = eventOf(userUid).get("uid");

        // when
        HttpStatusCode status = confirm(userUid);

        // then
        assertThat(status.value()).isEqualTo(204);
        assertThat(eventsOf(userUid)).isEqualTo(1);
        assertThat(eventOf(userUid).get("uid")).isEqualTo(eventId);
    }

    @Test
    @DisplayName("Two confirmations at the same moment leave one event")
    void simultaneousConfirmationsLeaveOneEvent() throws Exception {
        // given
        UUID userUid = createIndividual(freshEmail("twice")).getId();
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<HttpStatusCode> confirmation = () -> {
            together.await();
            return confirm(userUid);
        };

        // when
        List<HttpStatusCode> statuses = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (Future<HttpStatusCode> answer : threads.invokeAll(List.of(confirmation, confirmation))) {
                statuses.add(answer.get());
            }
        }

        // then
        assertThat(statuses).extracting(HttpStatusCode::value).containsExactly(204, 204);
        assertThat(eventsOf(userUid)).isEqualTo(1);
    }

    @Test
    @DisplayName("A profile change saved during the confirmation does not erase it")
    void profileChangeKeepsConfirmation() {
        // given
        UUID userUid = createIndividual(freshEmail("patch")).getId();

        // when
        transactionTemplate.executeWithoutResult(status -> {
            IndividualEntity readBeforeConfirmation = individualRepository.findActiveById(userUid).orElseThrow();
            confirm(userUid);
            readBeforeConfirmation.setPhoneNumber("+380441234568");
        });

        // then
        assertThat(jdbc.queryForObject("select phone_number from person.individuals where id = ?", String.class, userUid))
                .isEqualTo("+380441234568");
        assertThat(isConfirmed(userUid)).isTrue();
    }

    @Test
    @DisplayName("The registration of an unknown or archived user cannot be confirmed")
    void refusesUnknownAndArchived() {
        // given
        IndividualResponseDto archived = createIndividual(freshEmail("archived"));
        client.delete().uri("/api/v1/individuals/{id}", archived.getId()).exchange().expectStatus().isNoContent();

        // when / then
        assertThat(confirm(UUID.randomUUID()).value()).isEqualTo(404);
        assertThat(confirm(archived.getId()).value()).isEqualTo(404);
        assertThat(eventsOf(archived.getId())).isZero();
    }

    @Test
    @DisplayName("A confirmed registration cannot be rolled back: the user who gets the welcome email keeps the profile")
    void confirmedRegistrationIsNotRolledBack() {
        // given
        UUID userUid = createIndividual(freshEmail("confirmed")).getId();
        confirm(userUid);

        // when / then
        client.delete().uri("/api/v1/individuals/compensate-registration/{id}", userUid)
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.error").isEqualTo("REGISTRATION_ALREADY_CONFIRMED");
        assertThat(rowsOf("person.individuals", "id", userUid)).isEqualTo(1);
    }

    @Test
    @DisplayName("When Kafka is down, the registration is confirmed and the event is sent after Kafka is back")
    void eventWaitsForKafka() throws Exception {
        // given
        UUID userUid = createIndividual(freshEmail("kafka-down")).getId();
        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            // when
            HttpStatusCode status = confirm(userUid);
            Thread.sleep(Duration.ofSeconds(5));

            // then
            assertThat(status.value()).isEqualTo(204);
            assertThat(eventOf(userUid).get("sent_at")).isNull();
        } finally {
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }

        // then
        assertThat(firstMessage(userUid).value().get("eventId").toString())
                .isEqualTo(eventOf(userUid).get("uid").toString());
        awaitSent(userUid);
    }

    private HttpStatusCode confirm(UUID userUid) {
        return client.post().uri("/api/v1/individuals/confirm-registration/{id}", userUid)
                .exchange()
                .returnResult()
                .getStatus();
    }

    private boolean isConfirmed(UUID userUid) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select registration_completed_at is not null from person.individuals where id = ?", Boolean.class, userUid));
    }

    private int eventsOf(UUID userUid) {
        return rowsOf("person.outbox_events", "user_uid", userUid);
    }

    private Map<String, Object> eventOf(UUID userUid) {
        return jdbc.queryForMap("select uid, sent_at from person.outbox_events where user_uid = ?", userUid);
    }

    private void awaitSent(UUID userUid) {
        await().atMost(KAFKA_WAIT).until(() -> eventOf(userUid).get("sent_at") != null);
    }

    private ConsumerRecord<String, GenericRecord> firstMessage(UUID userUid) {
        List<ConsumerRecord<String, GenericRecord>> found = new ArrayList<>();
        try (KafkaConsumer<String, GenericRecord> consumer = consumer()) {
            await().atMost(KAFKA_WAIT).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(message -> {
                    if (userUid.toString().equals(message.key())) {
                        found.add(message);
                    }
                });
                return !found.isEmpty();
            });
        }
        return found.getFirst();
    }

    private KafkaConsumer<String, GenericRecord> consumer() {
        Map<String, Object> config = kafkaProperties.buildConsumerProperties();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class);
        KafkaConsumer<String, GenericRecord> consumer = new KafkaConsumer<>(config);
        consumer.subscribe(List.of(EventTopics.USER_REGISTERED));
        return consumer;
    }
}
