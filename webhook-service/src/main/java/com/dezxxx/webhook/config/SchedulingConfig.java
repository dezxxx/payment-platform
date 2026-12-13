package com.dezxxx.webhook.config;

import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(OutboxProperties.class)
public class SchedulingConfig {

    // the signature window and sent_at read the time from here, so a test can fix it
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
