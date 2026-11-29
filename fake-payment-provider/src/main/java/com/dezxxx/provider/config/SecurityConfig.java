package com.dezxxx.provider.config;

import com.dezxxx.provider.crypto.WebhookSigner;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.security.SecurityErrorWriter;
import com.dezxxx.provider.security.WebhookSignatureFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(NetworkProperties.class)
@RequiredArgsConstructor
public class SecurityConfig {

    private static final String ADMIN = "ADMIN";
    private static final String MERCHANT = "MERCHANT";

    private static final String[] INFRASTRUCTURE_ENDPOINTS = {
            "/actuator/health/**",
            "/actuator/info",
            "/actuator/prometheus",
            "/actuator/metrics/**",
            "/v3/api-docs/**",
            "/openapi/**",
            "/swagger-ui.html",
            "/swagger-ui/**",
            "/error"
    };

    private final SecurityErrorWriter errorWriter;

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    @Order(1)
    SecurityFilterChain webhookFilterChain(HttpSecurity http, WebhookSigner webhookSigner,
                                           NetworkProperties networkProperties) {
        return http
                .securityMatcher("/webhook/**")
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                .addFilterBefore(new WebhookSignatureFilter(webhookSigner, errorWriter, networkProperties),
                        AuthorizationFilter.class)
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain apiFilterChain(HttpSecurity http) {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(INFRASTRUCTURE_ENDPOINTS).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/merchants").hasRole(ADMIN)
                        .requestMatchers("/api/v1/transactions/**", "/api/v1/payouts/**").hasRole(MERCHANT)
                        .anyRequest().denyAll())
                .httpBasic(basic -> basic.authenticationEntryPoint(this::unauthorized))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(this::unauthorized)
                        .accessDeniedHandler(this::forbidden))
                .build();
    }

    private void unauthorized(HttpServletRequest request, HttpServletResponse response,
                              AuthenticationException ex) throws IOException {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"fake-payment-provider\"");
        errorWriter.write(response, ErrorCode.UNAUTHORIZED, "Login and secret key are required");
    }

    private void forbidden(HttpServletRequest request, HttpServletResponse response,
                           AccessDeniedException ex) throws IOException {
        errorWriter.write(response, ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.getDefaultMessage());
    }
}
