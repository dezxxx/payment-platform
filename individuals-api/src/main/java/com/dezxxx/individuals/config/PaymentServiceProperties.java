package com.dezxxx.individuals.config;

import jakarta.validation.constraints.NotBlank;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

// 8 s: payment-service may spend 2 provider attempts of 3 s each; past that the payment counts as not created
@Validated
@ConfigurationProperties(prefix = "individuals.payment-service")
public record PaymentServiceProperties(
        @NotBlank String baseUrl,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("8s") Duration responseTimeout) {
}
