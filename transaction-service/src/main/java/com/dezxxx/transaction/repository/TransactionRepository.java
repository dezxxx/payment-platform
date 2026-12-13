package com.dezxxx.transaction.repository;

import com.dezxxx.transaction.entity.transaction.TransactionEntity;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

// every query carries user_uid: ShardingSphere goes to one shard. The PENDING metrics and the lookup by
// payment_key are the exceptions: they read both shards
public interface TransactionRepository extends JpaRepository<TransactionEntity, UUID>,
        JpaSpecificationExecutor<TransactionEntity> {

    // empty when the requestId is already taken; a concurrent claim waits here until the first one ends.
    // The type is a literal: ShardingSphere rewrites CAST(:type AS payment_type) into broken SQL,
    // so each type has its own statement
    @Query(value = "INSERT INTO transactions (uid, user_uid, wallet_uid, amount, fee, payment_method_id, payment_key,"
            + " type, status, request_id)"
            + " VALUES (:uid, :userUid, :walletUid, :amount, :fee, :paymentMethodId, :paymentKey, 'DEPOSIT', 'PENDING',"
            + " :requestId)"
            + " ON CONFLICT (user_uid, request_id) DO NOTHING RETURNING uid", nativeQuery = true)
    Optional<UUID> claimDepositRequestId(UUID uid, UUID userUid, UUID walletUid, BigDecimal amount, BigDecimal fee,
                                         UUID paymentMethodId, UUID paymentKey, UUID requestId);

    @Query(value = "INSERT INTO transactions (uid, user_uid, wallet_uid, amount, fee, payment_key, type, status,"
            + " request_id)"
            + " VALUES (:uid, :userUid, :walletUid, :amount, :fee, :paymentKey, 'WITHDRAWAL', 'PENDING', :requestId)"
            + " ON CONFLICT (user_uid, request_id) DO NOTHING RETURNING uid", nativeQuery = true)
    Optional<UUID> claimWithdrawalRequestId(UUID uid, UUID userUid, UUID walletUid, BigDecimal amount,
                                            BigDecimal fee, UUID paymentKey, UUID requestId);

    @Query(value = "INSERT INTO transactions"
            + " (uid, user_uid, wallet_uid, target_wallet_uid, amount, fee, rate, target_amount, type, status,"
            + " request_id)"
            + " VALUES (:uid, :userUid, :walletUid, :targetWalletUid, :amount, :fee, :rate, :targetAmount,"
            + " 'TRANSFER', 'PENDING', :requestId)"
            + " ON CONFLICT (user_uid, request_id) DO NOTHING RETURNING uid", nativeQuery = true)
    Optional<UUID> claimTransferRequestId(UUID uid, UUID userUid, UUID walletUid, UUID targetWalletUid,
                                          BigDecimal amount, BigDecimal fee, BigDecimal rate,
                                          BigDecimal targetAmount, UUID requestId);

    Optional<TransactionEntity> findByUserUidAndRequestId(UUID userUid, UUID requestId);

    @Modifying
    @Query("update TransactionEntity t"
            + " set t.status = com.dezxxx.transaction.entity.transaction.TransactionStatus.COMPLETED,"
            + " t.modifiedAt = :modifiedAt where t.uid = :uid and t.userUid = :userUid")
    int completeTransfer(UUID uid, UUID userUid, Instant modifiedAt);

    Optional<TransactionEntity> findByUidAndUserUid(UUID uid, UUID userUid);

    // only a PENDING transaction: 0 rows means the outcome or the cancel came first. The type is compared as text,
    // as in TransactionSpecifications.ofType: ShardingSphere binds the parameter as varchar, and PostgreSQL has
    // no payment_type = varchar. The provider's id only fills an empty column (the cancel passes none).
    // clearAutomatically: the row read before the update is read again afterwards
    @Modifying(clearAutomatically = true)
    @Query("update TransactionEntity t set t.status = :status, t.failureReason = :failureReason,"
            + " t.providerPaymentId = coalesce(t.providerPaymentId, :providerPaymentId),"
            + " t.modifiedAt = :modifiedAt where t.uid = :uid and t.userUid = :userUid"
            + " and cast(t.type as String) = :type"
            + " and t.status = com.dezxxx.transaction.entity.transaction.TransactionStatus.PENDING")
    int finishPending(UUID uid, UUID userUid, String type, TransactionStatus status, String failureReason,
                      UUID providerPaymentId, Instant modifiedAt);

    // written once, only into an empty column; the status is not touched. A transfer has no payment key and
    // never reaches the provider, so it never matches. 0 rows: not found, a transfer, or the column is filled
    @Modifying(clearAutomatically = true)
    @Query("update TransactionEntity t set t.providerPaymentId = :providerPaymentId"
            + " where t.uid = :uid and t.userUid = :userUid"
            + " and t.paymentKey is not null and t.providerPaymentId is null")
    int setProviderPaymentIfEmpty(UUID uid, UUID userUid, UUID providerPaymentId);

    Optional<TransactionEntity> findByPaymentKey(UUID paymentKey);

    // for TransactionMetrics, both shards: native with an alias, ShardingSphere merges an aggregate by its alias
    @Query(value = "SELECT count(*) AS pending FROM transactions WHERE status = 'PENDING'", nativeQuery = true)
    long countPending();

    @Query(value = "SELECT max(EXTRACT(EPOCH FROM now() - created_at)) AS oldest FROM transactions"
            + " WHERE status = 'PENDING'", nativeQuery = true)
    Optional<Double> findOldestPendingAgeSeconds();
}
