package com.dezxxx.payment.config;

import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.net.http.HttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

// the clients come from the fake-payment-provider-client jar in Nexus; here they get the address, timeouts and login
@Configuration
public class FakePaymentProviderClientConfig {

    private static final String PROVIDER_BREAKER = "provider";

    @Bean
    HttpServiceProxyFactory providerClientFactory(RestClient.Builder builder, PaymentProperties properties) {
        PaymentProperties.Provider provider = properties.provider();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(provider.connectTimeout())
                .build();
        // the JDK factory's read timeout covers the whole body, not only the wait for the headers
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(provider.readTimeout());

        RestClient restClient = builder
                .baseUrl(provider.url())
                .requestFactory(requestFactory)
                .defaultHeaders(headers -> headers.setBasicAuth(provider.merchantId(), provider.secretKey()))
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient)).build();
    }

    // only a call without a result is repeated: no connection, a timeout, 5xx; a 4xx is the provider's answer
    @Bean
    RetryTemplate providerRetryTemplate(PaymentProperties properties) {
        PaymentProperties.Retry retry = properties.provider().retry();
        RetryPolicy policy = RetryPolicy.builder()
                .includes(HttpServerErrorException.class, ResourceAccessException.class)
                .maxRetries(retry.maxAttempts() - 1)
                .delay(retry.delay())
                .build();
        return new RetryTemplate(policy);
    }

    // settings from resilience4j.circuitbreaker.instances.provider
    @Bean
    CircuitBreaker providerCircuitBreaker(CircuitBreakerRegistry circuitBreakerRegistry) {
        return circuitBreakerRegistry.circuitBreaker(PROVIDER_BREAKER);
    }

    @Bean
    TransactionsApi transactionsApi(HttpServiceProxyFactory providerClientFactory) {
        return providerClientFactory.createClient(TransactionsApi.class);
    }

    @Bean
    PayoutsApi payoutsApi(HttpServiceProxyFactory providerClientFactory) {
        return providerClientFactory.createClient(PayoutsApi.class);
    }
}
