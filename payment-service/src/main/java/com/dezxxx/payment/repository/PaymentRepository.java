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

// every write is its own short DB transaction: the provider is never called with a DB transaction open
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByPaymentKey(UUID paymentKey);

    // 0 rows: a concurrent request with the same key inserted first; the caller reads that row.
    // The ids that may be null are text cast in SQL: a bare null parameter has no type for PostgreSQL
    @Transactional
    @Modifying
    @Query(value = """
            INSERT INTO payments (payment_key, user_uid, type, status, amount, currency_code, payment_method_uid,
                                  next_check_at)
            VALUES (:paymentKey, :userUid, :type, 'NEW', :amount, :currencyCode, CAST(:paymentMethodUid AS uuid),
                    :nextCheckAt)
            ON CONFLICT (payment_key) DO NOTHING
            """, nativeQuery = true)
    int insertNew(UUID paymentKey, UUID userUid, String type, BigDecimal amount, String currencyCode,
                  String paymentMethodUid, Instant nextCheckAt);

    // 0 rows: the outcome event came first and is not overwritten
    @Transactional
    @Modifying
    @Query(value = """
            UPDATE payments
            SET status = 'PENDING', provider_payment_id = CAST(:providerPaymentId AS uuid), updated_at = now()
            WHERE payment_key = :paymentKey AND status = 'NEW'
            """, nativeQuery = true)
    int markPending(UUID paymentKey, String providerPaymentId);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE payments
            SET status = 'FAILED', failure_reason = :failureReason, updated_at = now()
            WHERE payment_key = :paymentKey AND status = 'NEW'
            """, nativeQuery = true)
    int markFailed(UUID paymentKey, String failureReason);

    // the outcome event and a late provider answer never change the row at the same time;
    // NO KEY UPDATE is enough: the key columns of a payment never change
    @Query(value = "SELECT * FROM payments WHERE payment_key = :paymentKey FOR NO KEY UPDATE", nativeQuery = true)
    Optional<Payment> findByPaymentKeyForUpdate(UUID paymentKey);

    // the caller holds a DB transaction: the rows stay locked until it moves next_check_at, then another instance
    // does not see them until that time. The status is a literal: a cached plan can always use idx_payments_new
    @Query(value = """
            SELECT * FROM payments
            WHERE status = 'NEW' AND next_check_at <= :now AND check_attempts < :maxChecks
            ORDER BY next_check_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Payment> lockDueChecks(Instant now, int maxChecks, int limit);

    @Modifying
    @Query(value = """
            UPDATE payments SET check_attempts = check_attempts + 1, next_check_at = :nextCheckAt
            WHERE payment_id = :paymentId
            """, nativeQuery = true)
    void recordCheck(UUID paymentId, Instant nextCheckAt);

    // the outcome is unknown and every check is used up: support settles it with the provider
    @Query(value = "SELECT count(*) FROM payments WHERE status = 'NEW' AND check_attempts >= :maxChecks",
            nativeQuery = true)
    long countNewChecksUsedUp(int maxChecks);
}
