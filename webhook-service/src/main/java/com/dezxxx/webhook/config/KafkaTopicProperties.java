package com.dezxxx.webhook.config;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("webhook.kafka")
public record KafkaTopicProperties(@Positive int partitions) {
}
