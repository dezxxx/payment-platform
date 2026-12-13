package com.dezxxx.transaction.repository;

import com.dezxxx.transaction.entity.outbox.OutboxEventEntity;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

// only the insert goes through ShardingSphere; TransactionStatusPublisher reads and marks each shard directly
public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, UUID> {
}
