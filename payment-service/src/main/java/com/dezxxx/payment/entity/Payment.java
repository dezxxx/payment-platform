package com.dezxxx.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

// the row is created by PaymentRepository.insertNew, not by save
@Getter
@Setter
@Entity
@Table(name = "payments")
public class Payment {

    @Id
    private UUID paymentId;

    private UUID paymentKey;

    private UUID userUid;

    @Enumerated(EnumType.STRING)
    private PaymentType type;

    @Enumerated(EnumType.STRING)
    private PaymentStatus status;

    private BigDecimal amount;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(length = 3)
    private String currencyCode;

    private UUID paymentMethodUid;

    private UUID providerPaymentId;

    private String failureReason;

    private Instant nextCheckAt;

    private int checkAttempts;

    private Instant createdAt;

    @UpdateTimestamp
    private Instant updatedAt;
}
