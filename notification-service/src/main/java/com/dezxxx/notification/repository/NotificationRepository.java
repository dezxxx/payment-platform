package com.dezxxx.notification.repository;

import com.dezxxx.notification.entity.NotificationEntity;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface NotificationRepository extends JpaRepository<NotificationEntity, Long> {

    @Modifying
    @Query(value = """
            INSERT INTO notifications (event_id, user_uid, subject, message, created_by)
            VALUES (:eventId, :userUid, :subject, :message, :createdBy)
            ON CONFLICT (event_id) DO NOTHING
            """, nativeQuery = true)
    int insertIfEventIsNew(UUID eventId, UUID userUid, String subject, String message, String createdBy);

    List<NotificationEntity> findByUserUidOrderByCreatedAtDescIdDesc(UUID userUid, Pageable page);

    Optional<NotificationEntity> findByIdAndUserUid(Long id, UUID userUid);

    @Modifying
    @Query("""
            UPDATE NotificationEntity n SET n.notificationStatus = COMPLETED, n.modifiedAt = :now
            WHERE n.id = :id AND n.userUid = :userUid AND n.notificationStatus = NEW
            """)
    int markCompleted(Long id, UUID userUid, Instant now);
}
