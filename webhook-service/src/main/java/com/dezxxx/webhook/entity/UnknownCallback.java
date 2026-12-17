package com.dezxxx.webhook.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
@Table(name = "unknown_callbacks")
public class UnknownCallback {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID uid;

    private String provider;

    @Enumerated(EnumType.STRING)
    private UnknownCallbackCause cause;

    private String payload;

    @CreationTimestamp
    private Instant receivedAt;
}
