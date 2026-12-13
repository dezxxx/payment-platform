package com.dezxxx.webhook.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

@Getter
@Setter
@Entity
@Table(name = "outbox_events")
public class OutboxEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID uid;

    private String topic;

    private String eventKey;

    // Avro single-object encoding of the event: the publisher rebuilds the record from it
    private byte[] payload;

    private String traceparent;

    @CreationTimestamp
    private Instant createdAt;

    private Instant sentAt;
}
