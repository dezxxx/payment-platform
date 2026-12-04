package com.dezxxx.webhook.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

// one row per transaction, written only by the native queries of ProviderCallRepository
@Getter
@Entity
@Table(name = "provider_calls")
public class ProviderCall {

    @Id
    private UUID transactionId;

    @Enumerated(EnumType.STRING)
    private ProviderOperation operation;

    @JdbcTypeCode(SqlTypes.JSON)
    private String request;

    @Enumerated(EnumType.STRING)
    private ProviderCallStatus status;

    private boolean providerMayHaveCreated;

    private UUID providerOperationId;

    private int attempts;

    private String lastError;

    private Instant createdAt;

    private Instant updatedAt;
}
