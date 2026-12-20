package com.dezxxx.individuals.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "individuals.person-service")
public record PersonServiceProperties(
        @NotBlank String baseUrl,
        @DefaultValue("5s") Duration responseTimeout,
        @DefaultValue("3s") Duration confirmTimeout,
        @DefaultValue("2") @PositiveOrZero int confirmRetries,
        @DefaultValue("1s") Duration confirmRetryPause) {
}
