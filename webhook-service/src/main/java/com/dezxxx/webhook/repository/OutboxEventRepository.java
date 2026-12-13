package com.dezxxx.webhook.repository;

import com.dezxxx.webhook.entity.OutboxEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    // the row locks live until the publisher's COMMIT: another instance skips these rows instead of sending them twice
    @Query(value = """
            SELECT * FROM outbox_events
            WHERE sent_at IS NULL
            ORDER BY created_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> lockUnsent(int limit);

    @Modifying
    @Query("UPDATE OutboxEvent e SET e.sentAt = :sentAt WHERE e.uid = :uid")
    int markSent(UUID uid, Instant sentAt);

    @Query(value = "SELECT count(*) FROM outbox_events WHERE sent_at IS NULL", nativeQuery = true)
    long countUnsent();
}
