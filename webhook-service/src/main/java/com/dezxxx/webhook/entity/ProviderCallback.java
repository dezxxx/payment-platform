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
@Table(name = "provider_callbacks")
public class ProviderCallback {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID uid;

    private String provider;

    private UUID providerEventId;

    private String type;

    private UUID providerPaymentId;

    private UUID paymentKey;

    private String status;

    private String reason;

    private Instant occurredAt;

    private String payload;

    @CreationTimestamp
    private Instant receivedAt;
}
