package com.dezxxx.transaction.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("transaction.outbox")
public record OutboxProperties(Duration publishInterval, int batchSize, Duration sendTimeout) {
}
