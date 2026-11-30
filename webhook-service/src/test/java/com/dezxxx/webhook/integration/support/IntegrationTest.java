package com.dezxxx.webhook.integration.support;

import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

// one context per class, closed after it: two live contexts would both consume deposit-requested
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.tracing.export.otlp.enabled=false")
@AutoConfigureRestTestClient
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ActiveProfiles(IntegrationTest.BREAKER_NEVER_OPENS)
public abstract class IntegrationTest {

    protected static final String BREAKER_NEVER_OPENS = "breaker-never-opens";

    protected static final Duration KAFKA_WAIT = Duration.ofSeconds(30);

    protected static final String MERCHANT_ID = "m_platform";

    protected static final String SECRET_KEY = "sk_platform";

    protected static final String WEBHOOK_SECRET = "whsec_platform";

    protected static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.3.2");

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.2");

    protected static final FakeBank BANK = new FakeBank();

    // the bank's address goes in as a system property: a subclass's @DynamicPropertySource for webhook.bank.url
    // then always wins, while two @DynamicPropertySource values for one key have no promised order
    static {
        KAFKA.start();
        POSTGRES.start();
        BANK.start();
        System.setProperty("PROVIDER_URL", BANK.url());
    }

    @Autowired
    protected RestTestClient client;

    @Autowired
    protected KafkaTemplate<Object, Object> kafkaTemplate;

    @Autowired
    protected KafkaProperties kafkaProperties;

    @Autowired
    protected MeterRegistry meterRegistry;

    // short pauses so a whole retry series fits in a test
    @DynamicPropertySource
    static void platform(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.properties.schema.registry.url", () -> "mock://webhook-service");
        registry.add("webhook.bank.merchant-id", () -> MERCHANT_ID);
        registry.add("webhook.bank.secret-key", () -> SECRET_KEY);
        registry.add("webhook.bank.webhook-secret", () -> WEBHOOK_SECRET);
        registry.add("webhook.bank.connect-timeout", () -> "1s");
        // Spring counts the read timeout from the start of the request, connect included: it must stay longer than
        // the connect timeout, or a slow refusal (Windows retries a refused localhost connection for ~2 s) ends as unknown
        registry.add("webhook.bank.read-timeout", () -> "3s");
        registry.add("webhook.retry.unavailable.max-attempts", () -> "2");
        registry.add("webhook.retry.unavailable.first-delay", () -> "100ms");
        registry.add("webhook.retry.unavailable.max-delay", () -> "200ms");
        registry.add("webhook.retry.unknown-outcome.max-attempts", () -> "2");
        registry.add("webhook.retry.unknown-outcome.delay", () -> "200ms");
        registry.add("webhook.kafka.send-timeout", () -> "3s");
        // send() waits for the topic's metadata up to max.block.ms before send-timeout starts counting
        registry.add("spring.kafka.producer.properties.max.block.ms", () -> "3000");
    }

    @BeforeEach
    void resetBank() {
        BANK.reset();
    }

    protected ConsumerRecord<String, Object> firstMessage(String topic, String key) {
        List<ConsumerRecord<String, Object>> found = new ArrayList<>();
        try (KafkaConsumer<String, Object> consumer = consumer(topic)) {
            await().atMost(KAFKA_WAIT).until(() -> {
                pollInto(consumer, key, found);
                return !found.isEmpty();
            });
        }
        return found.getFirst();
    }

    // reads the topic for the whole period: a message that comes late is still caught
    protected boolean noMessage(String topic, String key, Duration period) {
        List<ConsumerRecord<String, Object>> found = new ArrayList<>();
        try (KafkaConsumer<String, Object> consumer = consumer(topic)) {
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

    protected RestTestClient.ResponseSpec sendWebhook(String path, String body, String signature) {
        return client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Signature", signature)
                .body(body)
                .exchange();
    }

    protected static String statusUpdate(String status, UUID transactionId, UUID userId) {
        return "{\"id\":\"" + UUID.randomUUID() + "\",\"status\":\"" + status + "\",\"externalId\":\""
                + transactionId + "\",\"metadata\":{\"userId\":\"" + userId + "\"}}";
    }

    // the bank's side of the signature, written apart from SignatureVerifier so a mistake there is caught
    protected static String bankSignature(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private KafkaConsumer<String, Object> consumer(String topic) {
        Map<String, Object> config = kafkaProperties.buildConsumerProperties();
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        KafkaConsumer<String, Object> consumer = new KafkaConsumer<>(config);
        consumer.subscribe(List.of(topic));
        return consumer;
    }

    private static void pollInto(KafkaConsumer<String, Object> consumer, String key,
                                 List<ConsumerRecord<String, Object>> found) {
        consumer.poll(Duration.ofMillis(500)).forEach(message -> {
            if (key.equals(message.key())) {
                found.add(message);
            }
        });
    }
}
