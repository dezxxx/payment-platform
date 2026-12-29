package com.dezxxx.webhook.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.springframework.data.domain.Persistable;

// the uid is the eventId; always new, so save() inserts without a SELECT
@Getter
@Setter
@Entity
@Table(name = "outbox_events")
public class OutboxEvent implements Persistable<UUID> {

    @Id
    private UUID uid;

    private String topic;

    private String eventKey;

    // Avro single-object encoding
    private byte[] payload;

    private String traceparent;

    @CreationTimestamp
    private Instant createdAt;

    private Instant sentAt;

    private Instant failedAt;

    private String failureReason;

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
