package com.dezxxx.provider.repository;

import com.dezxxx.provider.entity.Webhook;
import com.dezxxx.provider.entity.WebhookDirection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface WebhookRepository extends JpaRepository<Webhook, Long> {

    @Query(value = """
            SELECT * FROM webhooks
            WHERE direction = 'OUTBOUND' AND delivered = false AND attempts < :maxAttempts AND next_attempt_at <= now()
            ORDER BY next_attempt_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Webhook> lockDueOutbound(int limit, int maxAttempts);

    @Query("""
            SELECT min(w.createdAt) FROM Webhook w
            WHERE w.direction = :outbound AND w.delivered = false
            """)
    Optional<Instant> findOldestUndeliveredCreatedAt(WebhookDirection outbound);

    @Transactional
    @Modifying
    @Query("""
            UPDATE Webhook w SET w.delivered = true, w.deliveredAt = :deliveredAt, w.attempts = w.attempts + 1
            WHERE w.id = :id
            """)
    int markDelivered(Long id, Instant deliveredAt);

    @Transactional
    @Modifying
    @Query("""
            UPDATE Webhook w SET w.attempts = w.attempts + 1, w.lastError = :lastError,
                                 w.nextAttemptAt = :nextAttemptAt
            WHERE w.id = :id
            """)
    int markFailed(Long id, String lastError, Instant nextAttemptAt);
}
