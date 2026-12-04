package com.dezxxx.provider.config;

import com.dezxxx.provider.entity.PaymentMethod;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("provider")
public record PaymentMethodProperties(@NotEmpty Map<PaymentMethod, @Valid MethodRule> methods) {

    public record MethodRule(@NotNull @Positive BigDecimal limit, @NotNull Duration delay) {
    }
}
