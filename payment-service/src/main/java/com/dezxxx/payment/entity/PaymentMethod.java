package com.dezxxx.payment.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;

// filled by the migrations only; the service reads it
@Getter
@Entity
@Table(name = "payment_methods")
public class PaymentMethod {

    @Id
    private UUID uid;

    private String code;

    private String name;

    private String providerMethod;

    private boolean active;
}
