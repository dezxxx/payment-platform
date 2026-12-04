package com.dezxxx.webhook.config;

import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.ProviderWebhookRepository;
import com.dezxxx.webhook.security.SecurityErrorWriter;
import com.dezxxx.webhook.security.SignatureVerifier;
import com.dezxxx.webhook.security.WebhookSignatureFilter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

// nobody logs in here: the bank proves itself by the signature, everything else is infrastructure
@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(WebhookReceiverProperties.class)
public class SecurityConfig {

    private static final String[] INFRASTRUCTURE_ENDPOINTS = {
            "/actuator/health/**",
            "/actuator/info",
            "/actuator/prometheus",
            "/actuator/metrics/**",
            "/error"
    };

    // the filter is created here and not as a bean: a bean filter would also run on every other path
    @Bean
    @Order(1)
    SecurityFilterChain webhookFilterChain(HttpSecurity http, SignatureVerifier signatureVerifier,
                                           SecurityErrorWriter errorWriter,
                                           WebhookReceiverProperties receiverProperties,
                                           WebhookMetrics metrics,
                                           ProviderWebhookRepository providerWebhookRepository) {
        return statelessWithoutLogin(http)
                .securityMatcher("/webhook/**")
                .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                .addFilterBefore(new WebhookSignatureFilter(signatureVerifier, errorWriter, receiverProperties, metrics,
                                providerWebhookRepository),
                        AuthorizationFilter.class)
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain infrastructureFilterChain(HttpSecurity http) {
        return statelessWithoutLogin(http)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(INFRASTRUCTURE_ENDPOINTS).permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    private static HttpSecurity statelessWithoutLogin(HttpSecurity http) {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
    }
}
