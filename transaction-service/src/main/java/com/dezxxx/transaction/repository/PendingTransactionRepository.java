package com.dezxxx.transaction.repository;

import com.dezxxx.transaction.config.RecoveryProperties;
import com.dezxxx.transaction.config.ShardDataSources;
import com.dezxxx.transaction.entity.transaction.PendingTransaction;
import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// each shard on its own, past ShardingSphere: there is no user_uid to route by, and a shard that is down keeps back
// only its own transactions
@Slf4j
@Repository
@RequiredArgsConstructor
public class PendingTransactionRepository {

    // one statement moves next_check_at and returns the rows, so the pause is also the lease: another caller does not
    // get them until then. Pauses of 2, 4, 8 minutes, then max-pause
    private static final String CLAIM_DUE = """
            WITH due AS (
                SELECT uid FROM transactions
                WHERE status = 'PENDING' AND type <> 'TRANSFER' AND next_check_at <= now()
                ORDER BY next_check_at
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE transactions t
            SET check_attempts = t.check_attempts + 1,
                next_check_at = now() + LEAST(INTERVAL '1 minute' * (2 ^ LEAST(t.check_attempts + 1, 10)),
                                              make_interval(secs => ?))
            FROM due, wallets w, wallet_types wt
            WHERE t.uid = due.uid AND w.uid = t.wallet_uid AND wt.uid = w.wallet_type_uid
            RETURNING t.uid, t.user_uid, t.type::text AS type,
                CASE WHEN t.type = 'DEPOSIT' THEN t.amount + t.fee ELSE t.amount END AS payment_amount,
                wt.currency_code, t.payment_method_id, t.country
            """;

    private final ShardDataSources shardDataSources;
    private final RecoveryProperties properties;

    public List<PendingTransaction> claimDue() {
        List<PendingTransaction> claimed = new ArrayList<>();
        shardDataSources.byName().forEach((name, dataSource) -> {
            try {
                claimed.addAll(new JdbcTemplate(dataSource).query(CLAIM_DUE, PendingTransactionRepository::pending,
                        properties.batchSize(), (double) properties.maxPause().toSeconds()));
            } catch (DataAccessException ex) {
                log.error("Shard {} did not give its PENDING transactions, the next run takes them", name, ex);
            }
        });
        return claimed;
    }

    private static PendingTransaction pending(ResultSet row, int rowNumber) throws SQLException {
        return new PendingTransaction(
                row.getObject("uid", UUID.class),
                row.getObject("user_uid", UUID.class),
                TransactionPaymentType.valueOf(row.getString("type")),
                row.getBigDecimal("payment_amount"),
                row.getString("currency_code"),
                row.getObject("payment_method_id", UUID.class),
                row.getString("country"));
    }
}
