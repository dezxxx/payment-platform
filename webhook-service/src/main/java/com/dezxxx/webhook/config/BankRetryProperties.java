package com.dezxxx.webhook.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

// max-attempts counts the repeats after the first call, as Spring's back-offs do
@Validated
@ConfigurationProperties("webhook.retry")
public record BankRetryProperties(@Valid @NotNull Unavailable unavailable, @Valid @NotNull UnknownOutcome unknownOutcome) {

    public record Unavailable(@Positive int maxAttempts, @NotNull Duration firstDelay, @NotNull Duration maxDelay) {
    }

    public record UnknownOutcome(@Positive int maxAttempts, @NotNull Duration delay) {
    }
}
