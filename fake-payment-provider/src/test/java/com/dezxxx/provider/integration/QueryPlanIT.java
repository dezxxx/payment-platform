package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.integration.support.IntegrationTest;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;

// the WHERE of a partial index must be repeated word for word, or the planner never uses it;
// seqscan is switched off because on a nearly empty table a full scan is always cheaper
@DisplayName("Query plans: the simulator, the sender and the lists use their indexes")
class QueryPlanIT extends IntegrationTest {

    @Test
    @DisplayName("given the simulator's query of due deposits, when explained, then idx_transactions_pending")
    void simulatorUsesPendingIndexOfTransactions() {
        // when, then
        assertThat(explain("SELECT * FROM transactions WHERE status = 'PENDING' AND method = 'CARD'"
                + " AND created_at <= now() ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED"))
                .contains("idx_transactions_pending");
    }

    @Test
    @DisplayName("given the simulator's query of due payouts, when explained, then idx_payouts_pending")
    void simulatorUsesPendingIndexOfPayouts() {
        // when, then
        assertThat(explain("SELECT * FROM payouts WHERE status = 'PENDING' AND created_at <= now()"
                + " ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED"))
                .contains("idx_payouts_pending");
    }

    @Test
    @DisplayName("given the sender's query of due webhooks, when explained, then idx_webhooks_due")
    void senderUsesDueIndex() {
        // when, then
        assertThat(explain("SELECT * FROM webhooks WHERE direction = 'OUTBOUND' AND delivered = false"
                + " AND next_attempt_at <= now() ORDER BY next_attempt_at LIMIT 50 FOR UPDATE SKIP LOCKED"))
                .contains("idx_webhooks_due");
    }

    @Test
    @DisplayName("given a merchant's list for a period, when explained, then idx_transactions_merchant_date")
    void listUsesMerchantDateIndex() {
        // when, then
        assertThat(explain("SELECT * FROM transactions WHERE merchant_id = 1 AND created_at BETWEEN"
                + " '2026-11-01T00:00:00Z' AND '2026-11-30T00:00:00Z' ORDER BY created_at DESC LIMIT 20"))
                .contains("idx_transactions_merchant_date");
    }

    private String explain(String query) {
        return jdbc.execute((ConnectionCallback<String>) connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET enable_seqscan = off");
                List<String> lines = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery("EXPLAIN " + query)) {
                    while (rows.next()) {
                        lines.add(rows.getString(1));
                    }
                }
                statement.execute("RESET enable_seqscan");
                return String.join("\n", lines);
            }
        });
    }
}
