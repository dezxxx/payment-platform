package com.dezxxx.notification.config;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("notification.kafka")
public record KafkaConsumerProperties(@Positive int partitions, @NotNull Duration retryInterval,
                                      @Positive int retryAttempts) {
}
