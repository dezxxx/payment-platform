package com.dezxxx.provider.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("provider.admin")
public record AdminProperties(@NotBlank String username, @NotBlank String password) {
}
