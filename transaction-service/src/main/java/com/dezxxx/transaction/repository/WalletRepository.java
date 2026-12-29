package com.dezxxx.transaction.repository;

import com.dezxxx.transaction.entity.wallet.WalletEntity;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface WalletRepository extends JpaRepository<WalletEntity, UUID> {

    @Query("select w from WalletEntity w join fetch w.walletType"
            + " where w.uid = :walletUid and w.userUid = :userUid and w.archivedAt is null")
    Optional<WalletEntity> findActive(UUID walletUid, UUID userUid);

    @Query("select w from WalletEntity w join fetch w.walletType"
            + " where w.userUid = :userUid and w.archivedAt is null")
    List<WalletEntity> findAllActive(UUID userUid);

    // NO KEY UPDATE: FOR UPDATE would deadlock with the FOR KEY SHARE of a concurrent claim
    @Query(value = "SELECT * FROM wallets WHERE uid = :walletUid AND user_uid = :userUid AND archived_at IS NULL"
            + " FOR NO KEY UPDATE", nativeQuery = true)
    Optional<WalletEntity> findActiveForUpdate(UUID walletUid, UUID userUid);

    @Query("select w from WalletEntity w join fetch w.walletType"
            + " where w.uid in :walletUids and w.userUid = :userUid and w.archivedAt is null")
    List<WalletEntity> findAllActiveByUids(Collection<UUID> walletUids, UUID userUid);

    // ORDER BY uid: two opposite transfers lock the wallets in the same order
    @Query(value = "SELECT * FROM wallets WHERE uid IN (:walletUids) AND user_uid = :userUid AND archived_at IS NULL"
            + " ORDER BY uid FOR NO KEY UPDATE", nativeQuery = true)
    List<WalletEntity> findAllActiveForUpdate(Collection<UUID> walletUids, UUID userUid);

    // in the database: two credits at once both count
    @Modifying
    @Query("update WalletEntity w set w.balance = w.balance + :amount, w.modifiedAt = :modifiedAt"
            + " where w.uid = :walletUid and w.userUid = :userUid")
    int credit(UUID walletUid, UUID userUid, BigDecimal amount, Instant modifiedAt);

    @Modifying
    @Query("update WalletEntity w set w.balance = w.balance - :amount, w.modifiedAt = :modifiedAt"
            + " where w.uid = :walletUid and w.userUid = :userUid")
    int debit(UUID walletUid, UUID userUid, BigDecimal amount, Instant modifiedAt);
}
