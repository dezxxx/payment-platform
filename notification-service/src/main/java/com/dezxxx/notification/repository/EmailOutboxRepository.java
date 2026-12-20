package com.dezxxx.notification.repository;

import com.dezxxx.notification.entity.EmailOutboxEntity;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface EmailOutboxRepository extends JpaRepository<EmailOutboxEntity, Long> {

    @Modifying
    @Query(value = """
            INSERT INTO email_outbox (notification_id, recipient)
            SELECT id, :recipient FROM notifications WHERE event_id = :eventId
            """, nativeQuery = true)
    void queueEmailOfEvent(UUID eventId, String recipient);

    @Query(value = """
            SELECT * FROM email_outbox
            WHERE sent_at IS NULL AND failed_at IS NULL AND next_attempt_at <= :now
            ORDER BY next_attempt_at
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<EmailOutboxEntity> lockNextDue(Instant now);

    @Query("SELECT count(e) FROM EmailOutboxEntity e WHERE e.sentAt IS NULL AND e.failedAt IS NULL")
    long countUnsent();

    @Query("SELECT count(e) FROM EmailOutboxEntity e WHERE e.failedAt IS NOT NULL")
    long countFailed();
}
