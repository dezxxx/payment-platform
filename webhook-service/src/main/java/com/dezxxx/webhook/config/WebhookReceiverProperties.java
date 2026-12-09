package com.dezxxx.webhook.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("webhook.receiver")
public record WebhookReceiverProperties(@NotNull DataSize maxBodySize, @NotBlank String webhookSecret) {
}
