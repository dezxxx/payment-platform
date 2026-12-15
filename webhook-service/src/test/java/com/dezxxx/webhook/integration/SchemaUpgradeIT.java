package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;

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
@DisplayName("Upgrading a database of the previous release")
class SchemaUpgradeIT {

    // the last version released before
    private static final String RELEASED_VERSION = "001";

    private static final String LATEST_VERSION = "002";

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.2");

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));

    @Test
    @DisplayName("The old rows stay after the upgrade")
    void keepsTheOldJournal() {
        // given
        migrateTo(RELEASED_VERSION);
        UUID transactionUid = UUID.randomUUID();
        jdbc.update("INSERT INTO provider_webhooks (path, body, signature_valid, payment_key, outcome, response_status)"
                + " VALUES ('/webhook/payout', '{}', true, ?, 'SUCCESS', 200)", transactionUid);

        // when
        MigrateResult result = migrateTo(LATEST_VERSION);

        // then
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT outcome FROM provider_webhooks WHERE payment_key = ?", String.class,
                transactionUid)).isEqualTo("SUCCESS");
        assertThat(rows("provider_callbacks")).isZero();
        assertThat(rows("unknown_callbacks")).isZero();
        assertThat(rows("outbox_events")).isZero();
    }

    private int rows(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private static MigrateResult migrateTo(String version) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target(version)
                .load()
                .migrate();
    }
}
