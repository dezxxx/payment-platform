package com.dezxxx.webhook.unit.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@DisplayName("Settings of the webhook secret")
class WebhookReceiverPropertiesTest {

    private final ApplicationContextRunner service = new ApplicationContextRunner()
            .withUserConfiguration(Settings.class)
            .withPropertyValues("webhook.receiver.max-body-size=64KB", "webhook.receiver.timestamp-window=5m");

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("The service does not start without a webhook secret")
    void refusesBlankSecret(String secret) {
        // when, then
        service.withPropertyValues("webhook.receiver.providers.fake-payment-provider.webhook-secret=" + secret)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("Each provider has its own secret")
    void keepsSecretOfProvider() {
        // when, then
        service.withPropertyValues("webhook.receiver.providers.fake-payment-provider.webhook-secret=secret")
                .run(context -> {
                    WebhookReceiverProperties properties = context.getBean(WebhookReceiverProperties.class);
                    assertThat(properties.webhookSecretOf("fake-payment-provider")).contains("secret");
                    assertThat(properties.webhookSecretOf("other-bank")).isEmpty();
                });
    }

    @EnableConfigurationProperties(WebhookReceiverProperties.class)
    static class Settings {
    }
}
