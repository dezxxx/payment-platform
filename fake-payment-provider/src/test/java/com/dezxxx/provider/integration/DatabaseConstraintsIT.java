package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dezxxx.provider.integration.support.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

// each rule of the migrations is broken on purpose: a constraint lost from the migration turns its test red
@DisplayName("Database rules: the last line when the code misses a check")
class DatabaseConstraintsIT extends IntegrationTest {

    private static final String TRANSACTION = "INSERT INTO transactions (merchant_id, transaction_uid, amount, currency,"
            + " method, status, notification_url) VALUES (?, ?, ?, ?, ?, ?, 'http://m/w')";

    private static final String PAYOUT = "INSERT INTO payouts (merchant_id, transaction_uid, amount, currency, status,"
            + " notification_url) VALUES (?, ?, ?, ?, ?, 'http://m/w')";

    private long merchantId;

    @BeforeEach
    void insertMerchant() {
        merchantId = insertMerchant("m_1");
    }

    @Test
    @DisplayName("given a valid row, when inserting it, then it is stored: the rules below fail for their own reason only")
    void acceptsValidRows() {
        // when, then
        assertThatCode(() -> {
            jdbc.update(TRANSACTION, merchantId, "order-1", 0.01, "USD", "CARD", "PENDING");
            jdbc.update(PAYOUT, merchantId, "payout-1", 0.01, "USD", "PENDING");
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("given amount 0 or below, when inserting a transaction or a payout, then ck_*_amount refuses it")
    void refusesNonPositiveAmount() {
        // when, then
        assertRefused(() -> jdbc.update(TRANSACTION, merchantId, "order-1", 0, "USD", "CARD", "PENDING"),
                "ck_transactions_amount");
        assertRefused(() -> jdbc.update(PAYOUT, merchantId, "payout-1", -5, "USD", "PENDING"), "ck_payouts_amount");
    }

    @Test
    @DisplayName("given a currency not of three capital letters, when inserting, then ck_*_currency refuses it")
    void refusesBadCurrency() {
        // when, then
        assertRefused(() -> jdbc.update(TRANSACTION, merchantId, "order-1", 1, "usd", "CARD", "PENDING"),
                "ck_transactions_currency");
        assertRefused(() -> jdbc.update(PAYOUT, merchantId, "payout-1", 1, "US", "PENDING"), "ck_payouts_currency");
    }

    @Test
    @DisplayName("given an unknown method or status, when inserting, then the CHECK of the column refuses it")
    void refusesUnknownMethodAndStatus() {
        // when, then
        assertRefused(() -> jdbc.update(TRANSACTION, merchantId, "order-1", 1, "USD", "CASH", "PENDING"),
                "ck_transactions_method");
        assertRefused(() -> jdbc.update(TRANSACTION, merchantId, "order-1", 1, "USD", "CARD", "DONE"),
                "ck_transactions_status");
        assertRefused(() -> jdbc.update(PAYOUT, merchantId, "payout-1", 1, "USD", "DONE"), "ck_payouts_status");
    }

    @Test
    @DisplayName("given a transactionUid the merchant already used, when inserting it again, then the unique key refuses it; another merchant may use it")
    void keepsTransactionUidUniquePerMerchant() {
        // given
        long another = insertMerchant("m_2");
        jdbc.update(TRANSACTION, merchantId, "order-1", 1, "USD", "CARD", "PENDING");
        jdbc.update(PAYOUT, merchantId, "payout-1", 1, "USD", "PENDING");

        // when, then
        assertRefused(() -> jdbc.update(TRANSACTION, merchantId, "order-1", 2, "USD", "CARD", "PENDING"),
                "uk_transactions_merchant_transaction_uid");
        assertRefused(() -> jdbc.update(PAYOUT, merchantId, "payout-1", 2, "USD", "PENDING"),
                "uk_payouts_merchant_transaction_uid");
        assertThatCode(() -> jdbc.update(TRANSACTION, another, "order-1", 1, "USD", "CARD", "PENDING"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("given a merchant that does not exist, when inserting its operation, then the foreign key refuses it")
    void refusesOperationOfUnknownMerchant() {
        // when, then
        assertRefused(() -> jdbc.update(TRANSACTION, merchantId + 1000, "order-1", 1, "USD", "CARD", "PENDING"),
                "transactions_merchant_id_fkey");
    }

    @Test
    @DisplayName("given a merchant with operations, when deleting the merchant, then the foreign key refuses it")
    void refusesDeletingMerchantWithOperations() {
        // given
        jdbc.update(TRANSACTION, merchantId, "order-1", 1, "USD", "CARD", "PENDING");

        // when, then
        assertRefused(() -> jdbc.update("DELETE FROM merchants WHERE id = ?", merchantId),
                "transactions_merchant_id_fkey");
    }

    @Test
    @DisplayName("given a login already taken, when inserting a merchant, then uk_merchants_login refuses it")
    void keepsLoginUnique() {
        // when, then
        assertRefused(() -> insertMerchant("m_1"), "uk_merchants_login");
    }

    @Test
    @DisplayName("given an OUTBOUND webhook without an address or a due time, when inserting it, then ck_webhooks_outbound_target refuses it; INBOUND needs neither")
    void requiresTargetOfOutboundWebhook() {
        // given
        String webhook = "INSERT INTO webhooks (merchant_id, direction, event_type, entity_id, payload,"
                + " notification_url, next_attempt_at) VALUES (?, ?, 'TRANSACTION', 1, '{}', ?, ?::timestamptz)";

        // when, then
        assertRefused(() -> jdbc.update(webhook, merchantId, "OUTBOUND", null, "2026-11-26T10:00:00Z"),
                "ck_webhooks_outbound_target");
        assertRefused(() -> jdbc.update(webhook, merchantId, "OUTBOUND", "http://m/w", null),
                "ck_webhooks_outbound_target");
        assertThatCode(() -> jdbc.update(webhook, merchantId, "INBOUND", null, null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("given an unknown direction, event type or negative attempts, when inserting a webhook, then its CHECK refuses it")
    void refusesBrokenWebhook() {
        // given
        String webhook = "INSERT INTO webhooks (merchant_id, direction, event_type, entity_id, payload, attempts)"
                + " VALUES (?, ?, ?, 1, '{}', ?)";

        // when, then
        assertRefused(() -> jdbc.update(webhook, merchantId, "SIDEWAYS", "TRANSACTION", 0), "ck_webhooks_direction");
        assertRefused(() -> jdbc.update(webhook, merchantId, "INBOUND", "REFUND", 0), "ck_webhooks_event_type");
        assertRefused(() -> jdbc.update(webhook, merchantId, "INBOUND", "TRANSACTION", -1), "ck_webhooks_attempts");
    }

    private long insertMerchant(String login) {
        return jdbc.queryForObject("INSERT INTO merchants (login, secret_key_hash, webhook_secret_encrypted, name)"
                + " VALUES (?, 'hash', '\\x00'::bytea, 'shop') RETURNING id", Long.class, login);
    }

    private static void assertRefused(Runnable insert, String constraint) {
        assertThatThrownBy(insert::run)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }
}
