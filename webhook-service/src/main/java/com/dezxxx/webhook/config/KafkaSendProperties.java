package com.dezxxx.webhook.config;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("webhook.kafka")
public record KafkaSendProperties(@NotNull Duration sendTimeout, @Positive int partitions) {
}
