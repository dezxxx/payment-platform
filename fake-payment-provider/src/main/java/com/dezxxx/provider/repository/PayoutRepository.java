package com.dezxxx.provider.repository;

import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.Payout;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface PayoutRepository extends JpaRepository<Payout, Long> {

    // a repeat with the same transactionUid inserts 0 rows instead of failing the whole DB transaction
    @Modifying
    @Query(value = """
            INSERT INTO payouts (merchant_id, transaction_uid, amount, currency, status,
                                 notification_url, metadata)
            VALUES (:merchantId, :transactionUid, :amount, :currency, 'PENDING',
                    :notificationUrl, CAST(:metadata AS jsonb))
            ON CONFLICT (merchant_id, transaction_uid) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(Long merchantId, String transactionUid, BigDecimal amount, String currency,
                       String notificationUrl, String metadata);

    Optional<Payout> findByMerchantIdAndTransactionUid(Long merchantId, String transactionUid);

    Optional<Payout> findByUidAndMerchantId(UUID uid, Long merchantId);

    @Query("""
            SELECT p FROM Payout p
            WHERE p.merchant.id = :merchantId
              AND p.createdAt BETWEEN :from AND :to
            ORDER BY p.createdAt DESC
            """)
    List<Payout> findPage(Long merchantId, Instant from, Instant to, Pageable pageable);

    @Query(value = """
            SELECT * FROM payouts
            WHERE status = 'PENDING' AND created_at <= :createdBefore
            ORDER BY created_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Payout> lockPendingCreatedBefore(Instant createdBefore, int limit);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Payout> findWithLockByUid(UUID uid);

    @Modifying
    @Query("""
            UPDATE Payout p SET p.status = :status, p.updatedAt = CURRENT_TIMESTAMP
            WHERE p.id = :id AND p.status = :pending
            """)
    int finishPending(Long id, OperationStatus status, OperationStatus pending);
}
