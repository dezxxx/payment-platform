package com.dezxxx.person.repository;

import com.dezxxx.person.entity.OutboxEventEntity;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, UUID> {

    @Query(value = """
            SELECT * FROM person.outbox_events
            WHERE sent_at IS NULL AND failed_at IS NULL
            ORDER BY created_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEventEntity> lockUnsent(int limit);

    @Modifying
    @Query("UPDATE OutboxEventEntity e SET e.sentAt = :sentAt WHERE e.uid = :uid")
    int markSent(UUID uid, Instant sentAt);

    @Modifying
    @Query("UPDATE OutboxEventEntity e SET e.failedAt = :failedAt, e.failureReason = :failureReason WHERE e.uid = :uid")
    int markFailed(UUID uid, Instant failedAt, String failureReason);

    @Query("SELECT count(e) FROM OutboxEventEntity e WHERE e.sentAt IS NULL AND e.failedAt IS NULL")
    long countUnsent();

    @Query("SELECT count(e) FROM OutboxEventEntity e WHERE e.failedAt IS NOT NULL")
    long countFailed();
}
