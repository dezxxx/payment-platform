package com.dezxxx.payment.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

// checked at start: without the merchant keys the service does not start rather than fail every payment
@Validated
@ConfigurationProperties("payment")
public record PaymentProperties(@Valid @NotNull Provider provider,
                                @Valid @NotNull Notification notification,
                                @Valid @NotNull Reconciliation reconciliation,
                                @Valid @NotNull Kafka kafka,
                                @Valid @NotNull Metrics metrics) {

    public record Provider(@NotBlank String url,
                           @NotBlank String merchantId,
                           @NotBlank String secretKey,
                           @NotNull Duration connectTimeout,
                           @NotNull Duration readTimeout,
                           @Valid @NotNull Retry retry) {
    }

    public record Retry(@Positive int maxAttempts, @NotNull Duration delay) {
    }

    public record Notification(@NotBlank String url) {
    }

    public record Reconciliation(@NotNull Duration interval,
                                 @Positive int batchSize,
                                 @NotNull Duration firstCheckDelay,
                                 @NotNull Duration pendingCheckDelay,
                                 @NotNull Duration maxCheckDelay,
                                 @Positive int staleAfterChecks) {
    }

    public record Kafka(@NotBlank String deadLetterTopic,
                        @Positive int retryAttempts,
                        @NotNull Duration retryFirstDelay) {
    }

    public record Metrics(@NotNull Duration refreshInterval) {
    }
}
