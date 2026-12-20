package com.dezxxx.notification.config;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("notification.email")
public record EmailProperties(@NotBlank @Email String from, @NotNull Duration sendInterval,
                              @NotNull Duration retryInterval, @NotNull Duration giveUpAfter) {
}
