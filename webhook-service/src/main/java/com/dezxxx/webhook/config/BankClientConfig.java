package com.dezxxx.webhook.config;

import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.net.http.HttpClient;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

@Configuration
@EnableConfigurationProperties(BankProperties.class)
public class BankClientConfig {

    private static final String BANK_BREAKER = "bank";

    @Bean
    HttpServiceProxyFactory bankClientFactory(RestClient.Builder builder, BankProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .build();
        // the JDK factory's read timeout covers the whole body, not only the wait for the headers
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());

        RestClient restClient = builder
                .baseUrl(properties.url())
                .requestFactory(requestFactory)
                .defaultHeaders(headers -> headers.setBasicAuth(properties.merchantId(), properties.secretKey()))
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient)).build();
    }

    // settings from resilience4j.circuitbreaker.instances.bank
    @Bean
    CircuitBreaker bankCircuitBreaker(CircuitBreakerRegistry circuitBreakerRegistry) {
        return circuitBreakerRegistry.circuitBreaker(BANK_BREAKER);
    }

    @Bean
    TransactionsApi transactionsApi(HttpServiceProxyFactory bankClientFactory) {
        return bankClientFactory.createClient(TransactionsApi.class);
    }

    @Bean
    PayoutsApi payoutsApi(HttpServiceProxyFactory bankClientFactory) {
        return bankClientFactory.createClient(PayoutsApi.class);
    }
}
