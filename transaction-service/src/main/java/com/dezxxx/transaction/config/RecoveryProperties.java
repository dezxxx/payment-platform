package com.dezxxx.transaction.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("transaction.recovery")
public record RecoveryProperties(int batchSize, Duration maxPause) {
}
