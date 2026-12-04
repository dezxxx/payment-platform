package com.dezxxx.provider.config;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("provider.simulator")
public record SimulatorProperties(@Positive int batchSize) {
}
