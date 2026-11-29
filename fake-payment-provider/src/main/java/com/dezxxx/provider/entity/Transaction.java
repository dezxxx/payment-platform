package com.dezxxx.provider.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "transactions")
public class Transaction extends Operation {

    @Enumerated(EnumType.STRING)
    private PaymentMethod method;

    private String description;
}
