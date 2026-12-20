package com.dezxxx.person.repository;

import com.dezxxx.person.entity.IndividualEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.history.RevisionRepository;

public interface IndividualRepository extends JpaRepository<IndividualEntity, UUID>, RevisionRepository<IndividualEntity, UUID, Long> {

    @Query("select i from IndividualEntity i where i.id = :id and i.status <> com.dezxxx.person.entity.IndividualStatus.ARCHIVED")
    Optional<IndividualEntity> findActiveById(UUID id);

    // lower(), not the derived ...IgnoreCase (that one is upper()): only lower() can use uk_users_email_lower
    @Query("select i from IndividualEntity i where lower(i.user.email) = lower(:email)"
            + " and i.status <> com.dezxxx.person.entity.IndividualStatus.ARCHIVED")
    Optional<IndividualEntity> findActiveByEmail(String email);

    // a confirmation and a roll-back both lock the row at the first read: the second one waits and sees the result of the first
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from IndividualEntity i where i.id = :id and i.status <> com.dezxxx.person.entity.IndividualStatus.ARCHIVED")
    Optional<IndividualEntity> findActiveByIdLocked(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from IndividualEntity i where i.id = :id")
    Optional<IndividualEntity> findByIdLocked(UUID id);

    @Modifying
    @Query("update IndividualEntity i set i.registrationCompletedAt = :completedAt"
            + " where i.id = :id and i.registrationCompletedAt is null")
    int markRegistrationCompleted(UUID id, Instant completedAt);

    @Query("select count(i) from IndividualEntity i where i.registrationCompletedAt is null and i.created < :createdBefore"
            + " and i.status <> com.dezxxx.person.entity.IndividualStatus.ARCHIVED")
    long countUnconfirmedCreatedBefore(Instant createdBefore);
}
