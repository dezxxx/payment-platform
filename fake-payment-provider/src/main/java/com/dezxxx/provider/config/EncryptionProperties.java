package com.dezxxx.provider.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("provider.encryption")
public record EncryptionProperties(@NotBlank String password,
                                   @Pattern(regexp = "^([0-9a-fA-F]{2}){8,}$") String salt) {
}
