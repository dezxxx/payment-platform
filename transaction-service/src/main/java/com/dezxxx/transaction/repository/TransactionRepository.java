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

// user_uid in every query: ShardingSphere goes to one shard
public interface TransactionRepository extends JpaRepository<TransactionEntity, UUID>,
        JpaSpecificationExecutor<TransactionEntity> {

    // empty: the requestId is taken. The type is a literal: ShardingSphere breaks CAST(:type AS payment_type)
    @Query(value = "INSERT INTO transactions (uid, user_uid, wallet_uid, amount, fee, payment_method_id, country,"
            + " type, status, request_id)"
            + " VALUES (:uid, :userUid, :walletUid, :amount, :fee, :paymentMethodId, :country, 'DEPOSIT',"
            + " 'PENDING', :requestId)"
            + " ON CONFLICT (user_uid, request_id) DO NOTHING RETURNING uid", nativeQuery = true)
    Optional<UUID> claimDepositRequestId(UUID uid, UUID userUid, UUID walletUid, BigDecimal amount, BigDecimal fee,
                                         UUID paymentMethodId, String country, UUID requestId);

    @Query(value = "INSERT INTO transactions (uid, user_uid, wallet_uid, amount, fee, type, status,"
            + " request_id)"
            + " VALUES (:uid, :userUid, :walletUid, :amount, :fee, 'WITHDRAWAL', 'PENDING', :requestId)"
            + " ON CONFLICT (user_uid, request_id) DO NOTHING RETURNING uid", nativeQuery = true)
    Optional<UUID> claimWithdrawalRequestId(UUID uid, UUID userUid, UUID walletUid, BigDecimal amount,
                                            BigDecimal fee, UUID requestId);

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

    // 0 rows: the outcome or the cancel came first, or the provider's id differs
    @Modifying(clearAutomatically = true)
    @Query("update TransactionEntity t set t.status = :status, t.failureReason = :failureReason,"
            + " t.externalId = coalesce(t.externalId, :externalId),"
            + " t.modifiedAt = :modifiedAt where t.uid = :uid and t.userUid = :userUid"
            + " and cast(t.type as String) = :type"
            + " and t.status = com.dezxxx.transaction.entity.transaction.TransactionStatus.PENDING"
            + " and (t.externalId is null"
            + " or t.externalId = coalesce(:externalId, t.externalId))")
    int finishPending(UUID uid, UUID userUid, String type, TransactionStatus status, String failureReason,
                      UUID externalId, Instant modifiedAt);

    // 0 rows: not found, a transfer, or the id is already written
    @Modifying(clearAutomatically = true)
    @Query("update TransactionEntity t set t.externalId = :externalId"
            + " where t.uid = :uid and t.userUid = :userUid"
            + " and cast(t.type as String) <> 'TRANSFER' and t.externalId is null")
    int setProviderPaymentIfEmpty(UUID uid, UUID userUid, UUID externalId);

    // the alias is needed: ShardingSphere merges an aggregate by it
    @Query(value = "SELECT count(*) AS pending FROM transactions WHERE status = 'PENDING'", nativeQuery = true)
    long countPending();

    @Query(value = "SELECT max(EXTRACT(EPOCH FROM now() - created_at)) AS oldest FROM transactions"
            + " WHERE status = 'PENDING'", nativeQuery = true)
    Optional<Double> findOldestPendingAgeSeconds();
}
