package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

// a database of its own: the shared one of IntegrationTest is migrated to the last version at the start
@Testcontainers
@DisplayName("Schema upgrade: a database of the previous release keeps its rows")
class SchemaUpgradeIT {

    // the last version released before
    private static final String RELEASED_VERSION = "001";

    private static final String LATEST_VERSION = "003";

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.2");

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));

    @BeforeEach
    void startFromReleasedVersion() {
        jdbc.execute("DROP SCHEMA public CASCADE");
        jdbc.execute("CREATE SCHEMA public");
        migrateTo(RELEASED_VERSION);
    }

    @Test
    @DisplayName("given webhooks stored before event_id existed, when the new migrations run, then the rows stay and each one gets its own event_id")
    void givesEveryStoredWebhookItsOwnEventId() {
        // given
        Long merchantId = insertMerchant();
        insertWebhook(merchantId, "TRANSACTION", 1, "{}");
        insertWebhook(merchantId, "PAYOUT", 2, "{}");

        // when
        MigrateResult result = migrateTo(LATEST_VERSION);

        // then
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(2);
        List<UUID> eventIds = jdbc.queryForList("SELECT event_id FROM webhooks", UUID.class);
        assertThat(eventIds).hasSize(2).doesNotContainNull().doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("given a deposit, a payout and a notification stored with the old names, when the new migrations run,"
            + " then the ids stay and the notification has every field of the new form")
    void keepsPaymentIds() {
        // given
        Long merchantId = insertMerchant();
        UUID deposit = jdbc.queryForObject("INSERT INTO transactions (merchant_id, external_id, amount, currency, method,"
                + " status, notification_url) VALUES (?, 'order-1', 102.50, 'UAH', 'CARD', 'SUCCESS',"
                + " 'http://localhost/webhook') RETURNING uid", UUID.class, merchantId);
        UUID payout = jdbc.queryForObject("INSERT INTO payouts (merchant_id, external_id, amount, currency, status,"
                + " notification_url) VALUES (?, 'order-2', 50.00, 'UAH', 'PENDING', 'http://localhost/webhook')"
                + " RETURNING uid", UUID.class, merchantId);
        insertWebhook(merchantId, "TRANSACTION", 1, "{\"id\":\"" + deposit + "\",\"status\":\"SUCCESS\",\"reason\":null,"
                + "\"externalId\":\"order-1\",\"metadata\":null}");

        // when
        migrateTo(LATEST_VERSION);

        // then
        assertThat(jdbc.queryForObject("SELECT uid FROM transactions WHERE transaction_uid = 'order-1'",
                UUID.class)).isEqualTo(deposit);
        assertThat(jdbc.queryForObject("SELECT uid FROM payouts WHERE transaction_uid = 'order-2'",
                UUID.class)).isEqualTo(payout);
        assertThat(jdbc.queryForObject("SELECT payload ->> 'uid' FROM webhooks", String.class))
                .isEqualTo(deposit.toString());
        assertThat(jdbc.queryForObject("SELECT payload ->> 'transactionUid' FROM webhooks", String.class))
                .isEqualTo("order-1");
        assertThat(jdbc.queryForObject("SELECT payload ->> 'status' FROM webhooks", String.class)).isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("SELECT payload ->> 'type' FROM webhooks", String.class)).isEqualTo("PAYMENT");
        assertThat(jdbc.queryForObject("SELECT payload ->> 'eventId' = event_id::text FROM webhooks", Boolean.class))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT (payload ->> 'occurredAt')::timestamptz = created_at FROM webhooks",
                Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT jsonb_exists_any(payload, array['id', 'externalId']) FROM webhooks",
                Boolean.class)).isFalse();
    }

    private Long insertMerchant() {
        return jdbc.queryForObject("INSERT INTO merchants (login, secret_key_hash, webhook_secret_encrypted, name)"
                + " VALUES ('m_platform', 'hash', '\\x00', 'Platform') RETURNING id", Long.class);
    }

    private void insertWebhook(Long merchantId, String eventType, long entityId, String payload) {
        jdbc.update("INSERT INTO webhooks (merchant_id, direction, event_type, entity_id, payload, notification_url,"
                + " next_attempt_at) VALUES (?, 'OUTBOUND', ?, ?, CAST(? AS jsonb), 'http://localhost/webhook', now())",
                merchantId, eventType, entityId, payload);
    }

    private static MigrateResult migrateTo(String version) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target(version)
                .load()
                .migrate();
    }
}
