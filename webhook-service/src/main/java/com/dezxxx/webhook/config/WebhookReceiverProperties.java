package com.dezxxx.webhook.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("webhook.receiver")
public record WebhookReceiverProperties(@NotNull DataSize maxBodySize,
                                        @NotNull Duration timestampWindow,
                                        @NotEmpty Map<String, @Valid ProviderSettings> providers) {

    public Optional<String> webhookSecretOf(String provider) {
        return Optional.ofNullable(providers.get(provider)).map(ProviderSettings::webhookSecret);
    }

    public record ProviderSettings(@NotBlank String webhookSecret) {
    }
}
