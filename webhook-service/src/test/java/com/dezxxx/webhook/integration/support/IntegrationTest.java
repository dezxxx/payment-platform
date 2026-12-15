package com.dezxxx.webhook.integration.support;

import static org.awaitility.Awaitility.await;

import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

// one context per class, closed after it
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.tracing.export.otlp.enabled=false")
@AutoConfigureTracing
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class IntegrationTest {

    protected static final Duration KAFKA_WAIT = Duration.ofSeconds(30);

    protected static final String WEBHOOK_SECRET = "whsec_platform";

    protected static final String WEBHOOK_PATH = "/api/v1/webhooks/fake-payment-provider";

    protected static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.3.2");

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.2");

    static {
        KAFKA.start();
        POSTGRES.start();
    }

    @LocalServerPort
    protected int port;

    protected RestTestClient client;

    @Autowired
    protected KafkaProperties kafkaProperties;

    @Autowired
    protected MeterRegistry meterRegistry;

    @Autowired
    protected JdbcTemplate jdbc;

    // the JDK client sends a request once: a repeat after a 503 is the provider's business, not the test's
    @BeforeEach
    void bindClientToServer() {
        client = RestTestClient.bindToServer(new JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port)
                .build();
        jdbc.update("DELETE FROM provider_callbacks");
        jdbc.update("DELETE FROM unknown_callbacks");
        jdbc.update("DELETE FROM outbox_events");
    }

    @DynamicPropertySource
    static void platform(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.properties.schema.registry.url", () -> "mock://webhook-service");
        registry.add("webhook.receiver.providers.fake-payment-provider.webhook-secret", () -> WEBHOOK_SECRET);
        registry.add("webhook.outbox.send-timeout", () -> "3s");
        // a paused database fails a query in 3 s instead of hanging it
        registry.add("spring.datasource.hikari.data-source-properties.socketTimeout", () -> "3");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "3000");
        // send() waits for the topic's metadata up to max.block.ms before send-timeout starts counting
        registry.add("spring.kafka.producer.properties.max.block.ms", () -> "3000");
    }

    protected ConsumerRecord<String, GenericRecord> firstMessage(String topic, String key) {
        List<ConsumerRecord<String, GenericRecord>> found = new ArrayList<>();
        try (KafkaConsumer<String, GenericRecord> consumer = consumer(topic)) {
            await().atMost(KAFKA_WAIT).until(() -> {
                pollInto(consumer, key, found);
                return !found.isEmpty();
            });
        }
        return found.getFirst();
    }

    // reads the topic for the whole period: a message that comes late is still caught
    protected boolean noMessage(String topic, String key, Duration period) {
        List<ConsumerRecord<String, GenericRecord>> found = new ArrayList<>();
        try (KafkaConsumer<String, GenericRecord> consumer = consumer(topic)) {
            long end = System.nanoTime() + period.toNanos();
            while (System.nanoTime() < end && found.isEmpty()) {
                pollInto(consumer, key, found);
            }
        }
        return found.isEmpty();
    }

    // 0 before the first increment registers the counter
    protected double counted(String name, String... tags) {
        Counter counter = meterRegistry.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    // signed as the provider signs it now: "timestamp.body" with the webhook secret
    protected RestTestClient.ResponseSpec sendSigned(String path, String body) {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        return send(path, body, timestamp, providerSignature(timestamp, body));
    }

    protected RestTestClient.ResponseSpec send(String path, String body, String timestamp, String signature) {
        return client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Webhook-Timestamp", timestamp)
                .header("X-Webhook-Signature", signature)
                .body(body)
                .exchange();
    }

    protected static String notification(UUID eventId, UUID externalId, UUID transactionUid, String status,
                                         String reason) {
        String reasonField = reason == null ? "" : ",\"reason\":\"" + reason + "\"";
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"PAYMENT\",\"uid\":\"" + externalId
                + "\",\"transactionUid\":\"" + transactionUid + "\",\"status\":\"" + status
                + "\",\"occurredAt\":\"2026-12-11T10:00:00Z\"" + reasonField + "}";
    }

    // the provider's side of the signature, written apart from SignatureVerifier so a mistake there is caught
    protected static String providerSignature(String timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private KafkaConsumer<String, GenericRecord> consumer(String topic) {
        Map<String, Object> config = kafkaProperties.buildConsumerProperties();
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        // the event is published before the test subscribes
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class);
        KafkaConsumer<String, GenericRecord> consumer = new KafkaConsumer<>(config);
        consumer.subscribe(List.of(topic));
        return consumer;
    }

    private static void pollInto(KafkaConsumer<String, GenericRecord> consumer, String key,
                                 List<ConsumerRecord<String, GenericRecord>> found) {
        consumer.poll(Duration.ofMillis(500)).forEach(message -> {
            if (key.equals(message.key())) {
                found.add(message);
            }
        });
    }
}
