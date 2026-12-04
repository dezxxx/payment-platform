package com.dezxxx.provider.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("provider.network")
public record NetworkProperties(@NotBlank String webhookSecret, @NotNull DataSize maxBodySize) {
}
