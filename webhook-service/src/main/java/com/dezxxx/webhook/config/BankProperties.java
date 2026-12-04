package com.dezxxx.webhook.config;

import com.dezxxx.provider.client.model.TransactionRequestDto;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("webhook.bank")
public record BankProperties(@NotBlank String url,
                             @NotBlank String merchantId,
                             @NotBlank String secretKey,
                             @NotBlank String webhookSecret,
                             @NotNull Duration connectTimeout,
                             @NotNull Duration readTimeout,
                             @NotNull TransactionRequestDto.MethodEnum depositMethod) {
}
