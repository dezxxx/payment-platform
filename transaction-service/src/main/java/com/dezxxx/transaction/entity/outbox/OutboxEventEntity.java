package com.dezxxx.transaction.entity.outbox;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

// the uid is the eventId; always new, so save() inserts without a SELECT
@Getter
@Setter
@Entity
@Table(name = "outbox_events")
public class OutboxEventEntity implements Persistable<UUID> {

    @Id
    private UUID uid;

    private Instant createdAt;

    private UUID transactionUid;

    private UUID userUid;

    private String eventType;

    @JdbcTypeCode(SqlTypes.JSON)
    private String payload;

    private String traceparent;

    private Instant sentAt;

    @Override
    public UUID getId() {
        return uid;
    }

    @Override
    @Transient
    public boolean isNew() {
        return true;
    }
}
