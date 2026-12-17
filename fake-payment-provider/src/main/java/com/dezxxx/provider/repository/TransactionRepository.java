package com.dezxxx.provider.repository;

import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.Transaction;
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

public interface TransactionRepository extends JpaRepository<Transaction, Long> {

    // a repeat with the same transactionUid inserts 0 rows instead of failing the whole DB transaction
    @Modifying
    @Query(value = """
            INSERT INTO transactions (merchant_id, transaction_uid, amount, currency, method, status,
                                      description, notification_url, metadata)
            VALUES (:merchantId, :transactionUid, :amount, :currency, :method, 'PENDING',
                    :description, :notificationUrl, CAST(:metadata AS jsonb))
            ON CONFLICT (merchant_id, transaction_uid) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(Long merchantId, String transactionUid, BigDecimal amount, String currency,
                       String method, String description, String notificationUrl, String metadata);

    Optional<Transaction> findByMerchantIdAndTransactionUid(Long merchantId, String transactionUid);

    Optional<Transaction> findByUidAndMerchantId(UUID uid, Long merchantId);

    @Query("""
            SELECT t FROM Transaction t
            WHERE t.merchant.id = :merchantId
              AND t.createdAt BETWEEN :from AND :to
            ORDER BY t.createdAt DESC
            """)
    List<Transaction> findPage(Long merchantId, Instant from, Instant to, Pageable pageable);

    @Query(value = """
            SELECT * FROM transactions
            WHERE status = 'PENDING' AND method = :method AND created_at <= :createdBefore
            ORDER BY created_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Transaction> lockPendingCreatedBefore(String method, Instant createdBefore, int limit);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Transaction> findWithLockByUid(UUID uid);

    @Modifying
    @Query("""
            UPDATE Transaction t SET t.status = :status, t.updatedAt = CURRENT_TIMESTAMP
            WHERE t.id = :id AND t.status = :pending
            """)
    int finishPending(Long id, OperationStatus status, OperationStatus pending);
}
