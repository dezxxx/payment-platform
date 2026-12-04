package com.dezxxx.webhook.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("webhook.notification")
public record NotificationProperties(@NotBlank String transactionUrl, @NotBlank String payoutUrl) {
}
