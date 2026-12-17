package com.dezxxx.provider.entity;

import jakarta.persistence.Column;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MappedSuperclass;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

@Getter
@Setter
@MappedSuperclass
public abstract class Operation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // DEFAULT uuidv7() in the table: Hibernate leaves the column out of the INSERT and reads the value back
    @Generated
    @Column(updatable = false)
    private UUID uid;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "merchant_id")
    private Merchant merchant;

    private String transactionUid;

    private BigDecimal amount;

    private String currency;

    @Enumerated(EnumType.STRING)
    private OperationStatus status;

    private String notificationUrl;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, String> metadata;

    @CreationTimestamp
    private Instant createdAt;

    @UpdateTimestamp
    private Instant updatedAt;

    // a repeat with the same transactionUid is accepted only with the same terms; 500 and 500.00 are the same amount
    public boolean hasSameTerms(BigDecimal amount, String currency, String notificationUrl,
                                Map<String, String> metadata) {
        return this.amount.compareTo(amount) == 0
                && this.currency.equals(currency)
                && this.notificationUrl.equals(notificationUrl)
                && orEmpty(this.metadata).equals(orEmpty(metadata));
    }

    private static Map<String, String> orEmpty(Map<String, String> metadata) {
        return metadata == null ? Map.of() : metadata;
    }
}
