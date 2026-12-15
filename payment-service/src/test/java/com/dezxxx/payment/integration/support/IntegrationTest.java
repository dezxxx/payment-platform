package com.dezxxx.payment.integration.support;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.awaitility.Awaitility.await;

import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.api.model.PaymentTypeDto;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.tracing.export.otlp.enabled=false")
@AutoConfigureTracing
@Import(TestTokens.class)
public abstract class IntegrationTest {

    protected static final String PAYMENTS = "/api/v1/payments";

    protected static final String TRANSACTIONS = "/api/v1/transactions";

    protected static final String PAYOUTS = "/api/v1/payouts";

    protected static final String MERCHANT_ID = "m_platform";

    protected static final String SECRET_KEY = "sk_platform";

    protected static final UUID CARD = UUID.fromString("00000000-0000-0000-0000-000000000002");

    protected static final Duration KAFKA_WAIT = Duration.ofSeconds(30);

    // longer than the read timeout below: the provider "does not answer"
    protected static final int SLOWER_THAN_READ_TIMEOUT_MS = 1500;

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.2");

    protected static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.3.2");

    // HTTP/1.1 only, as the real provider answers: the JDK client asks plain HTTP to upgrade to HTTP/2, and WireMock
    // accepts the upgrade and then breaks the stream
    protected static final WireMockServer PROVIDER = new WireMockServer(wireMockConfig().dynamicPort()
            .http2PlainDisabled(true));

    static {
        POSTGRES.start();
        KAFKA.start();
        PROVIDER.start();
    }

    // every call carries the service token, as individuals-api sends it; anonymousClient sends none
    protected RestTestClient client;

    protected RestTestClient anonymousClient;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected MeterRegistry meterRegistry;

    @Autowired
    protected KafkaProperties kafkaProperties;

    @Autowired
    protected KafkaTemplate<Object, Object> kafkaTemplate;

    // no pause between the provider attempts; the breaker never opens, so one test's failures do not close the
    // provider for the next one
    @DynamicPropertySource
    static void platform(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.kafka.properties.schema.registry.url", () -> "mock://payment-service");
        registry.add("payment.provider.url", PROVIDER::baseUrl);
        registry.add("payment.provider.merchant-id", () -> MERCHANT_ID);
        registry.add("payment.provider.secret-key", () -> SECRET_KEY);
        registry.add("payment.provider.read-timeout", () -> "1s");
        registry.add("payment.provider.retry.delay", () -> "0ms");
        registry.add("payment.kafka.retry-first-delay", () -> "100ms");
        // the reconciliation looks often, but a row is due only when a test makes it due
        registry.add("payment.reconciliation.interval", () -> "200ms");
        registry.add("payment.reconciliation.first-check-delay", () -> "1h");
        registry.add("payment.metrics.refresh-interval", () -> "200ms");
        registry.add("resilience4j.circuitbreaker.instances.provider.minimum-number-of-calls", () -> "1000");
        registry.add("resilience4j.circuitbreaker.instances.provider.sliding-window-size", () -> "1000");
    }

    // the JDK client: the WireMock jar brings Apache HttpClient, which would send a POST again after a 503
    @Autowired
    void clients(@Value("${local.server.port}") int port) {
        anonymousClient = RestTestClient.bindToServer(new JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port)
                .build();
        client = anonymousClient.mutate()
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + TestTokens.service())
                .build();
    }

    @BeforeEach
    void resetProvider() {
        PROVIDER.resetAll();
    }

    protected RestTestClient.ResponseSpec create(CreatePaymentRequestDto request) {
        return client.post().uri(PAYMENTS)
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .exchange();
    }

    protected static CreatePaymentRequestDto deposit(UUID transactionUid, String amount) {
        return new CreatePaymentRequestDto(transactionUid, UUID.randomUUID(), PaymentTypeDto.DEPOSIT,
                new BigDecimal(amount), "UAH")
                .paymentMethodId(CARD)
                .country("UKR");
    }

    protected static CreatePaymentRequestDto withdrawal(UUID transactionUid, String amount) {
        return new CreatePaymentRequestDto(transactionUid, UUID.randomUUID(), PaymentTypeDto.WITHDRAWAL,
                new BigDecimal(amount), "UAH");
    }

    protected static void providerAnswers(String path, ResponseDefinitionBuilder answer) {
        PROVIDER.stubFor(post(urlEqualTo(path)).willReturn(answer));
    }

    // the provider's answer to a new operation: 201 with its own id; fits a transaction and a payout
    protected static ResponseDefinitionBuilder created(UUID externalId, UUID transactionUid) {
        return aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"uid\":\"" + externalId + "\",\"merchantId\":\"" + MERCHANT_ID
                        + "\",\"amount\":1010.00,\"currency\":\"UAH\",\"status\":\"PENDING\","
                        + "\"createdAt\":\"2026-12-08T10:00:00Z\",\"transactionUid\":\"" + transactionUid + "\"}");
    }

    protected static ResponseDefinitionBuilder refused(int status, String error) {
        return aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"error\":\"" + error + "\",\"message\":\"The provider refused\"}");
    }

    protected static List<LoggedRequest> providerCalls(String path, UUID transactionUid) {
        return PROVIDER.findAll(postRequestedFor(urlEqualTo(path)).withRequestBody(containing(transactionUid.toString())));
    }

    protected static String merchantBasicAuth() {
        return "Basic " + Base64.getEncoder()
                .encodeToString((MERCHANT_ID + ":" + SECRET_KEY).getBytes(StandardCharsets.UTF_8));
    }

    protected Map<String, Object> paymentRow(UUID transactionUid) {
        return jdbc.queryForMap("SELECT payment_id, status, external_id, failure_reason FROM payments"
                + " WHERE transaction_uid = ?", transactionUid);
    }

    protected int paymentRows(UUID transactionUid) {
        return jdbc.queryForObject("SELECT count(*) FROM payments WHERE transaction_uid = ?", Integer.class, transactionUid);
    }

    // a row the service left NEW: it died between the row and the provider's answer; its first check is far ahead
    protected void insertNew(UUID transactionUid, UUID userUid, String type, String amount, UUID paymentMethodUid) {
        jdbc.update("INSERT INTO payments (transaction_uid, user_uid, type, status, amount, currency_code,"
                        + " payment_method_uid, next_check_at)"
                        + " VALUES (?, ?, ?, 'NEW', ?, 'UAH', ?, now() + interval '1 hour')",
                transactionUid, userUid, type, new BigDecimal(amount), paymentMethodUid);
    }

    // the reconciliation takes the row on its next run
    protected void makeDueForCheck(UUID transactionUid, int checksDone) {
        jdbc.update("UPDATE payments SET next_check_at = now(), check_attempts = ? WHERE transaction_uid = ?",
                checksDone, transactionUid);
    }

    // 0 before the first increment registers the counter
    protected double counted(String name, String... tags) {
        Counter counter = meterRegistry.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    protected ConsumerRecord<String, Object> firstMessage(String topic, String key) {
        Map<String, Object> config = kafkaProperties.buildConsumerProperties();
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<ConsumerRecord<String, Object>> found = new ArrayList<>();
        try (KafkaConsumer<String, Object> consumer = new KafkaConsumer<>(config)) {
            consumer.subscribe(List.of(topic));
            await().atMost(KAFKA_WAIT).until(() -> {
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
}
