package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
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
@DisplayName("Schema upgrade: a shard of the previous release keeps its rows")
class SchemaUpgradeIT {

    // the last version released before
    private static final String RELEASED_VERSION = "003";

    private static final String LATEST_VERSION = "004";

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
    @DisplayName("given a finished withdrawal and a transfer, when the new migrations run, then the balance and the rows stay,"
            + " payment_key is gone, external_id and the outbox are empty")
    void keepsWalletsAndTransactions() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = insertWallet(user);
        UUID withdrawal = insertTransaction(user, wallet, "WITHDRAWAL", "COMPLETED", UUID.randomUUID());
        UUID transfer = insertTransaction(user, wallet, "TRANSFER", "COMPLETED", null);

        // when
        MigrateResult result = migrateTo(LATEST_VERSION);

        // then
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT balance FROM wallets WHERE uid = ?", BigDecimal.class, wallet))
                .isEqualByComparingTo("898.00");
        assertThat(transaction(withdrawal)).containsEntry("status", "COMPLETED")
                .containsEntry("external_id", null)
                .containsEntry("check_attempts", 0);
        assertThat(transaction(transfer)).containsEntry("status", "COMPLETED")
                .containsEntry("external_id", null);
        assertThat(paymentKeyColumns()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
    }

    @Test
    @DisplayName("given a PENDING withdrawal known by its payment key, when the new migrations run, then they stop and the"
            + " key stays: without it the outcome would never find the transaction")
    void stopsWhilePaymentIsUnfinished() {
        // given
        UUID user = UUID.randomUUID();
        insertTransaction(user, insertWallet(user), "WITHDRAWAL", "PENDING", UUID.randomUUID());

        // when / then
        assertThatThrownBy(() -> migrateTo(LATEST_VERSION)).isInstanceOf(FlywayException.class)
                .hasMessageContaining("finish them before the upgrade");
        assertThat(paymentKeyColumns()).isEqualTo(1);
    }

    private Integer paymentKeyColumns() {
        return jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public'"
                + " AND table_name = 'transactions' AND column_name = 'payment_key'", Integer.class);
    }

    private UUID insertWallet(UUID user) {
        return jdbc.queryForObject("INSERT INTO wallets (name, wallet_type_uid, user_uid, status, balance)"
                + " VALUES ('Main USD', '00000000-0000-0000-0000-000000000840', ?, 'ACTIVE', 898.00) RETURNING uid",
                UUID.class, user);
    }

    private UUID insertTransaction(UUID user, UUID wallet, String type, String status, UUID paymentKey) {
        return jdbc.queryForObject("INSERT INTO transactions (user_uid, wallet_uid, amount, fee, type, status,"
                + " payment_key, request_id) VALUES (?, ?, 100.00, 2.00, CAST(? AS payment_type), ?, ?, ?)"
                + " RETURNING uid", UUID.class, user, wallet, type, status, paymentKey, UUID.randomUUID());
    }

    private Map<String, Object> transaction(UUID uid) {
        return jdbc.queryForMap("SELECT status, external_id, check_attempts FROM transactions WHERE uid = ?", uid);
    }

    private static MigrateResult migrateTo(String version) {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target(version)
                .load()
                .migrate();
    }
}
