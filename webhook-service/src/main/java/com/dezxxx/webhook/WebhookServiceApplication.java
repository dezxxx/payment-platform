package com.dezxxx.webhook;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

// nobody logs in here: without the exclusion Boot creates a user and prints its password to the log
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class WebhookServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(WebhookServiceApplication.class, args);
    }
}
