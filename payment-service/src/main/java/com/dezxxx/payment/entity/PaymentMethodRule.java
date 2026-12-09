package com.dezxxx.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

// filled by the migrations only; an empty country is the rule for every country
@Getter
@Entity
@Table(name = "payment_method_rules")
public class PaymentMethodRule {

    @Id
    private UUID uid;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_method_uid")
    private PaymentMethod paymentMethod;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(length = 3)
    private String currencyCode;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(length = 3)
    private String countryAlpha3;

    private BigDecimal minAmount;

    private BigDecimal maxAmount;
}
