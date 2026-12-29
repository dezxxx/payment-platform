package com.dezxxx.payment.repository;

import com.dezxxx.payment.entity.Payment;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

// each write is its own transaction: none is open during a call to the provider
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByTransactionUid(UUID transactionUid);

    // 0 rows: the key exists. The cast: a bare null parameter has no type for PostgreSQL
    @Transactional
    @Modifying
    @Query(value = """
            INSERT INTO payments (transaction_uid, user_uid, type, status, amount, currency_code, payment_method_uid,
                                  next_check_at)
            VALUES (:transactionUid, :userUid, :type, 'NEW', :amount, :currencyCode, CAST(:paymentMethodUid AS uuid),
                    :nextCheckAt)
            ON CONFLICT (transaction_uid) DO NOTHING
            """, nativeQuery = true)
    int insertNew(UUID transactionUid, UUID userUid, String type, BigDecimal amount, String currencyCode,
                  String paymentMethodUid, Instant nextCheckAt);

    // 0 rows: the outcome event came first
    @Transactional
    @Modifying
    @Query(value = """
            UPDATE payments
            SET status = 'PENDING', external_id = CAST(:externalId AS uuid), updated_at = now(),
                check_attempts = 0, next_check_at = :nextCheckAt
            WHERE transaction_uid = :transactionUid AND status = 'NEW'
            """, nativeQuery = true)
    int markPending(UUID transactionUid, String externalId, Instant nextCheckAt);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE payments
            SET status = 'FAILED', failure_reason = :failureReason, updated_at = now()
            WHERE transaction_uid = :transactionUid AND status = 'NEW'
            """, nativeQuery = true)
    int markFailed(UUID transactionUid, String failureReason);

    // 0 rows: the outcome or a check came first
    @Transactional
    @Modifying
    @Query(value = """
            UPDATE payments
            SET status = 'FAILED', failure_reason = :failureReason, updated_at = now()
            WHERE transaction_uid = :transactionUid AND status = 'NEW' AND check_attempts = 0
            """, nativeQuery = true)
    int markFailedBeforeChecks(UUID transactionUid, String failureReason);

    // 0 rows: the outcome event came first
    @Transactional
    @Modifying
    @Query(value = """
            UPDATE payments
            SET status = :status, failure_reason = :failureReason, updated_at = now()
            WHERE transaction_uid = :transactionUid AND status = 'PENDING'
            """, nativeQuery = true)
    int finishPending(UUID transactionUid, String status, String failureReason);

    // the outcome event and a late provider answer wait for each other
    @Query(value = "SELECT * FROM payments WHERE transaction_uid = :transactionUid FOR NO KEY UPDATE", nativeQuery = true)
    Optional<Payment> findByTransactionUidForUpdate(UUID transactionUid);

    // literal statuses: a cached plan can always use idx_payments_unfinished
    @Query(value = """
            SELECT * FROM payments
            WHERE status IN ('NEW', 'PENDING') AND next_check_at <= :now
            ORDER BY next_check_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Payment> lockDueChecks(Instant now, int limit);

    @Modifying
    @Query(value = """
            UPDATE payments SET check_attempts = check_attempts + 1, next_check_at = :nextCheckAt
            WHERE payment_id = :paymentId
            """, nativeQuery = true)
    void recordCheck(UUID paymentId, Instant nextCheckAt);

    @Query(value = "SELECT count(*) FROM payments WHERE status = 'NEW' AND check_attempts >= :checks",
            nativeQuery = true)
    long countNewAfterChecks(int checks);
}
