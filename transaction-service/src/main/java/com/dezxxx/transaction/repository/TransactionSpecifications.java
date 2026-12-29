package com.dezxxx.transaction.repository;

import com.dezxxx.transaction.entity.transaction.TransactionEntity;
import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.jpa.domain.Specification;

public final class TransactionSpecifications {

    private TransactionSpecifications() {
    }

    public static Specification<TransactionEntity> ofUser(UUID userUid) {
        return (root, query, cb) -> cb.equal(root.get("userUid"), userUid);
    }

    public static Specification<TransactionEntity> ofWallet(UUID walletUid) {
        return walletUid == null ? unrestricted() : (root, query, cb) -> cb.equal(root.get("walletUid"), walletUid);
    }

    public static Specification<TransactionEntity> ofType(TransactionPaymentType type) {
        // as text: ShardingSphere binds varchar, PostgreSQL has no payment_type = varchar
        return type == null ? unrestricted()
                : (root, query, cb) -> cb.equal(root.get("type").cast(String.class), type.name());
    }

    public static Specification<TransactionEntity> ofStatus(TransactionStatus status) {
        return status == null ? unrestricted() : (root, query, cb) -> cb.equal(root.get("status"), status);
    }

    public static Specification<TransactionEntity> createdFrom(Instant from) {
        return from == null ? unrestricted()
                : (root, query, cb) -> cb.greaterThanOrEqualTo(root.get("createdAt"), from);
    }

    public static Specification<TransactionEntity> createdBefore(Instant to) {
        return to == null ? unrestricted() : (root, query, cb) -> cb.lessThan(root.get("createdAt"), to);
    }

    private static Specification<TransactionEntity> unrestricted() {
        return Specification.unrestricted();
    }
}
