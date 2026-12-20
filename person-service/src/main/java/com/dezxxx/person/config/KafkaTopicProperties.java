package com.dezxxx.person.config;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("person.kafka")
public record KafkaTopicProperties(@Positive int partitions) {
}
