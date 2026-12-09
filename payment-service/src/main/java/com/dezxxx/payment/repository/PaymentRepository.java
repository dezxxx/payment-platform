package com.dezxxx.payment.repository;

import com.dezxxx.payment.entity.Payment;
import java.math.BigDecimal;
import java.time.Instant;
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
            INSERT INTO payments (payment_key, user_uid, type, status, amount, currency_code, payment_method_uid)
            VALUES (:paymentKey, :userUid, :type, 'NEW', :amount, :currencyCode, CAST(:paymentMethodUid AS uuid))
            ON CONFLICT (payment_key) DO NOTHING
            """, nativeQuery = true)
    int insertNew(UUID paymentKey, UUID userUid, String type, BigDecimal amount, String currencyCode,
                  String paymentMethodUid);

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

    // the status is a literal, not a parameter: a cached plan can always use the partial index idx_payments_new
    @Query(value = "SELECT count(*) FROM payments WHERE status = 'NEW' AND created_at < :createdBefore",
            nativeQuery = true)
    long countNewCreatedBefore(Instant createdBefore);
}
