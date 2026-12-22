package com.dezxxx.person.config;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("person.outbox")
public record OutboxProperties(@NotNull Duration publishInterval, @Positive int batchSize,
                               @NotNull Duration sendTimeout) {
}
