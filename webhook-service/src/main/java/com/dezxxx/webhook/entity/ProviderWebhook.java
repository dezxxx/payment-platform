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
@Table(name = "provider_webhooks")
public class ProviderWebhook {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String path;

    private String body;

    private String signature;

    private boolean signatureValid;

    private UUID transactionId;

    private UUID providerOperationId;

    private String outcome;

    private Integer responseStatus;

    private String error;

    @CreationTimestamp
    private Instant receivedAt;

    private Instant answeredAt;
}
