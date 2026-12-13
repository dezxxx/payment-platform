package com.dezxxx.provider.config;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("provider.webhook")
public record WebhookDeliveryProperties(@Positive int batchSize,
                                        @NotNull Duration lease,
                                        @Positive int maxAttempts,
                                        @NotNull Duration firstRetryDelay,
                                        @NotNull Duration maxRetryDelay,
                                        @NotNull Duration connectTimeout,
                                        @NotNull Duration readTimeout) {
}
