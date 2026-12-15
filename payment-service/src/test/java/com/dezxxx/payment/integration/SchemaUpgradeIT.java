package com.dezxxx.payment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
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
    private static final String RELEASED_VERSION = "002";

    private static final String LATEST_VERSION = "003";

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.2");

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));

    @Test
    @DisplayName("given a NEW and a SUCCESS payment of the previous release, when the new migrations run, then both keep their ids and the NEW one is due for its first check")
    void keepsPaymentsAndMakesNewOnesDue() {
        // given
        migrateTo(RELEASED_VERSION);
        UUID stuck = insertPayment("NEW");
        UUID finished = insertPayment("SUCCESS");
        UUID externalId = UUID.randomUUID();
        jdbc.update("UPDATE payments SET provider_payment_id = ? WHERE payment_key = ?", externalId, finished);

        // when
        MigrateResult result = migrateTo(LATEST_VERSION);

        // then
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(1);
        assertThat(payment(stuck)).containsEntry("status", "NEW")
                .containsEntry("check_attempts", 0)
                .containsEntry("due", true);
        assertThat(payment(finished)).containsEntry("status", "SUCCESS")
                .containsEntry("check_attempts", 0)
                .containsEntry("external_id", externalId);
        assertThat(nextCheckAtDefault()).isNull();
    }

    private UUID insertPayment(String status) {
        UUID transactionUid = UUID.randomUUID();
        jdbc.update("INSERT INTO payments (payment_key, user_uid, type, status, amount, currency_code)"
                + " VALUES (?, ?, 'WITHDRAWAL', ?, 100.00, 'USD')", transactionUid, UUID.randomUUID(), status);
        return transactionUid;
    }

    private Map<String, Object> payment(UUID transactionUid) {
        return jdbc.queryForMap("SELECT status, check_attempts, external_id, next_check_at <= now() AS due"
                + " FROM payments"
                + " WHERE transaction_uid = ?", transactionUid);
    }

    private String nextCheckAtDefault() {
        return jdbc.queryForObject("SELECT column_default FROM information_schema.columns"
                + " WHERE table_name = 'payments' AND column_name = 'next_check_at'", String.class);
    }

    private static MigrateResult migrateTo(String version) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target(version)
                .load()
                .migrate();
    }
}
