package com.dezxxx.notification.integration.support;

import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.tracing.export.enabled=false",
                "spring.kafka.properties.schema.registry.url=mock://notification-service",
                "notification.kafka.retry-interval=100ms",
                "notification.kafka.retry-attempts=2",
                "notification.email.retry-interval=1s"})
@AutoConfigureRestTestClient
@Import(TestTokens.class)
public abstract class IntegrationTest {

    private static final String POSTGRES_IMAGE = "postgres:18.2";

    private static final String KAFKA_IMAGE = "apache/kafka:4.3.2";

    private static final String MAILPIT_IMAGE = "axllent/mailpit:v1.35.1";

    private static final int SMTP_PORT = 1025;

    private static final int MAILPIT_API_PORT = 8025;

    protected static final Duration WAIT = Duration.ofSeconds(30);

    @ServiceConnection
    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(POSTGRES_IMAGE);

    @ServiceConnection
    protected static final KafkaContainer KAFKA = new KafkaContainer(KAFKA_IMAGE);

    protected static final GenericContainer<?> MAILPIT = new GenericContainer<>(MAILPIT_IMAGE)
            .withExposedPorts(SMTP_PORT, MAILPIT_API_PORT)
            .waitingFor(Wait.forHttp("/readyz").forPort(MAILPIT_API_PORT));

    static {
        KAFKA.start();
        POSTGRES.start();
        MAILPIT.start();
    }

    protected RestTestClient client;

    protected RestTestClient anonymousClient;

    @Autowired
    protected JdbcTemplate jdbc;

    @DynamicPropertySource
    static void mailServer(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.host", MAILPIT::getHost);
        registry.add("spring.mail.port", () -> MAILPIT.getMappedPort(SMTP_PORT));
    }

    @Autowired
    void clients(RestTestClient restTestClient) {
        anonymousClient = restTestClient;
        client = restTestClient.mutate()
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + TestTokens.service())
                .build();
    }

    protected static String mailpitApiUrl() {
        return "http://" + MAILPIT.getHost() + ":" + MAILPIT.getMappedPort(MAILPIT_API_PORT) + "/api/v1";
    }

    protected static String freshEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID() + "@example.org";
    }

    protected int rowsOf(String table, String column, Object value) {
        Integer count = jdbc.queryForObject(
                "select count(*) from " + table + " where " + column + " = ?", Integer.class, value);
        return count == null ? 0 : count;
    }

    protected Long notificationIdOf(UUID eventId) {
        return jdbc.queryForObject("select id from notifications where event_id = ?", Long.class, eventId);
    }

    protected long insertNotification(UUID userUid, String status) {
        Long id = jdbc.queryForObject("""
                insert into notifications (event_id, user_uid, subject, message, notification_status, created_by)
                values (?, ?, 'Wallet topped up', 'Your deposit has been credited to your wallet', ?, 'SYSTEM')
                returning id
                """, Long.class, UUID.randomUUID(), userUid, status);
        return id == null ? 0 : id;
    }
}
