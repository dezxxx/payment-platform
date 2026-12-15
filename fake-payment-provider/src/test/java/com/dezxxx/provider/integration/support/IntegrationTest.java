package com.dezxxx.provider.integration.support;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.MerchantRequestDto;
import com.dezxxx.provider.api.model.PayoutRequestDto;
import com.dezxxx.provider.api.model.TransactionRequestDto;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
public abstract class IntegrationTest {

    private static final String POSTGRES_IMAGE = "postgres:18.2";

    protected static final String ADMIN_USER = "admin";

    protected static final String ADMIN_PASSWORD = "test-admin-password";

    protected static final String NETWORK_SECRET = "test-network-secret";

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(POSTGRES_IMAGE);

    protected static final FakeWebhookReceiver FAKE_WEBHOOK_RECEIVER = new FakeWebhookReceiver();

    static {
        POSTGRES.start();
        FAKE_WEBHOOK_RECEIVER.start();
    }

    // sends no credentials; asAdmin() and asMerchant(...) add Basic Auth
    @Autowired
    protected RestTestClient client;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("provider.admin.username", () -> ADMIN_USER);
        registry.add("provider.admin.password", () -> ADMIN_PASSWORD);
        registry.add("provider.encryption.password", () -> "test-encryption-password");
        registry.add("provider.encryption.salt", () -> "0123456789abcdef0123456789abcdef");
        registry.add("provider.network.webhook-secret", () -> NETWORK_SECRET);
        // the tests run the simulator, the delivery and the gauge themselves; scheduled runs would race with them
        registry.add("provider.simulator.interval", () -> "1000d");
        registry.add("provider.webhook.delivery-interval", () -> "1000d");
        registry.add("provider.metrics.refresh-interval", () -> "1000d");
    }

    @BeforeEach
    void cleanDatabase() {
        jdbc.update("DELETE FROM webhooks");
        jdbc.update("DELETE FROM transactions");
        jdbc.update("DELETE FROM payouts");
        jdbc.update("DELETE FROM merchants");
        FAKE_WEBHOOK_RECEIVER.reset();
    }

    protected RestTestClient asAdmin() {
        return withBasicAuth(ADMIN_USER, ADMIN_PASSWORD);
    }

    protected RestTestClient asMerchant(MerchantCredentialsDto merchant) {
        return withBasicAuth(merchant.getMerchantId(), merchant.getSecretKey());
    }

    protected RestTestClient withBasicAuth(String login, String password) {
        String token = Base64.getEncoder().encodeToString((login + ":" + password).getBytes(StandardCharsets.UTF_8));
        return client.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + token).build();
    }

    protected MerchantCredentialsDto register(String name) {
        return asAdmin().post().uri("/api/v1/merchants")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new MerchantRequestDto(name))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(MerchantCredentialsDto.class)
                .returnResult()
                .getResponseBody();
    }

    protected static TransactionRequestDto depositRequest(String transactionUid, String amount,
                                                   TransactionRequestDto.MethodEnum method) {
        return new TransactionRequestDto()
                .transactionUid(transactionUid)
                .amount(new BigDecimal(amount))
                .currency("USD")
                .method(method)
                .notificationUrl(FAKE_WEBHOOK_RECEIVER.url("/webhook/transaction"));
    }

    protected static PayoutRequestDto payoutRequest(String transactionUid, String amount) {
        return new PayoutRequestDto()
                .transactionUid(transactionUid)
                .amount(new BigDecimal(amount))
                .currency("USD")
                .notificationUrl(FAKE_WEBHOOK_RECEIVER.url("/webhook/payout"));
    }

    // the simulator finishes an operation once its method's delay has passed since created_at
    protected void moveTransactionCreatedAtBack(UUID uid, int seconds) {
        jdbc.update("UPDATE transactions SET created_at = created_at - make_interval(secs => ?) WHERE uid = ?",
                seconds, uid);
    }

    protected void movePayoutCreatedAtBack(UUID uid, int seconds) {
        jdbc.update("UPDATE payouts SET created_at = created_at - make_interval(secs => ?) WHERE uid = ?",
                seconds, uid);
    }

    protected String transactionStatus(UUID uid) {
        return jdbc.queryForObject("SELECT status FROM transactions WHERE uid = ?", String.class, uid);
    }

    protected String payoutStatus(UUID uid) {
        return jdbc.queryForObject("SELECT status FROM payouts WHERE uid = ?", String.class, uid);
    }

    protected int countWebhooks(String direction, String eventType) {
        return jdbc.queryForObject("SELECT count(*) FROM webhooks WHERE direction = ? AND event_type = ?",
                Integer.class, direction, eventType);
    }

    protected double counterValue(String name, String... tags) {
        Counter counter = meterRegistry.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }
}
