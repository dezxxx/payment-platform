package com.dezxxx.individuals.config;

import com.dezxxx.currency.client.api.CurrencyRateApi;
import com.dezxxx.individuals.gateway.keycloak.client.KeycloakClient;
import com.dezxxx.notification.client.api.NotificationsApi;
import com.dezxxx.payment.client.api.PaymentsApi;
import com.dezxxx.person.client.api.IndividualsApi;
import com.dezxxx.transaction.client.api.TransactionsApi;
import com.dezxxx.transaction.client.api.WalletsApi;
import com.dezxxx.transaction.client.model.TransactionStatusDto;
import com.dezxxx.transaction.client.model.TransactionTypeDto;
import io.netty.channel.ChannelOption;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.ConversionService;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import reactor.netty.http.client.HttpClient;

@Configuration
@EnableConfigurationProperties({KeycloakProperties.class,
                                PersonServiceProperties.class,
                                TransactionServiceProperties.class,
                                CurrencyRateServiceProperties.class,
                                PaymentServiceProperties.class,
                                NotificationServiceProperties.class})
public class HttpClientsConfig {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    @Bean
    WebClient keycloakWebClient(WebClient.Builder builder, KeycloakProperties properties) {
        return builder
                .baseUrl(properties.baseUrl())
                .clientConnector(connector(properties.responseTimeout()))
                .build();
    }

    @Bean
    WebClient personWebClient(WebClient.Builder builder, PersonServiceProperties properties,
                              KeycloakClient keycloakClient) {
        return serviceWebClient(builder, properties.baseUrl(), properties.responseTimeout(), keycloakClient);
    }

    @Bean
    WebClient transactionWebClient(WebClient.Builder builder, TransactionServiceProperties properties,
                                   KeycloakClient keycloakClient) {
        return serviceWebClient(builder, properties.baseUrl(), properties.responseTimeout(), keycloakClient);
    }

    @Bean
    WebClient currencyRateWebClient(WebClient.Builder builder, CurrencyRateServiceProperties properties,
                                    KeycloakClient keycloakClient) {
        return serviceWebClient(builder, properties.baseUrl(), properties.responseTimeout(), keycloakClient);
    }

    // its own connect timeout: the confirm answers PENDING within a second when payment-service is not there
    @Bean
    WebClient paymentWebClient(WebClient.Builder builder, PaymentServiceProperties properties,
                               KeycloakClient keycloakClient) {
        return serviceWebClient(builder, properties.baseUrl(), properties.connectTimeout(),
                properties.responseTimeout(), keycloakClient);
    }

    @Bean
    WebClient notificationWebClient(WebClient.Builder builder, NotificationServiceProperties properties,
                                    KeycloakClient keycloakClient) {
        return serviceWebClient(builder, properties.baseUrl(), properties.responseTimeout(), keycloakClient);
    }

    @Bean
    CurrencyRateApi currencyRateApi(WebClient currencyRateWebClient) {
        return client(currencyRateWebClient, CurrencyRateApi.class);
    }

    @Bean
    PaymentsApi paymentsApi(WebClient paymentWebClient) {
        return client(paymentWebClient, PaymentsApi.class);
    }

    @Bean
    NotificationsApi notificationsApi(WebClient notificationWebClient) {
        return client(notificationWebClient, NotificationsApi.class);
    }

    @Bean
    IndividualsApi individualsApi(WebClient personWebClient) {
        return client(personWebClient, IndividualsApi.class);
    }

    @Bean
    WalletsApi walletsApi(WebClient transactionWebClient) {
        return transactionClient(transactionWebClient, WalletsApi.class);
    }

    @Bean
    TransactionsApi transactionsApi(WebClient transactionWebClient) {
        return transactionClient(transactionWebClient, TransactionsApi.class);
    }

    // ?type=deposit: by default the proxy writes an enum by its constant name (DEPOSIT), the contract wants the value
    public static ConversionService transactionQueryValues() {
        DefaultFormattingConversionService conversions = new DefaultFormattingConversionService();
        conversions.addConverter(TransactionTypeDto.class, String.class, TransactionTypeDto::getValue);
        conversions.addConverter(TransactionStatusDto.class, String.class, TransactionStatusDto::getValue);
        return conversions;
    }

    private static WebClient serviceWebClient(WebClient.Builder builder, String baseUrl, Duration responseTimeout,
                                              KeycloakClient keycloakClient) {
        return serviceWebClient(builder, baseUrl, CONNECT_TIMEOUT, responseTimeout, keycloakClient);
    }

    private static WebClient serviceWebClient(WebClient.Builder builder, String baseUrl, Duration connectTimeout,
                                              Duration responseTimeout, KeycloakClient keycloakClient) {
        return builder
                .baseUrl(baseUrl)
                .clientConnector(connector(connectTimeout, responseTimeout))
                .filter(serviceToken(keycloakClient))
                .build();
    }

    private static <T> T client(WebClient webClient, Class<T> api) {
        return HttpServiceProxyFactory
                .builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(api);
    }

    private static <T> T transactionClient(WebClient webClient, Class<T> api) {
        return HttpServiceProxyFactory
                .builderFor(WebClientAdapter.create(webClient))
                .conversionService(transactionQueryValues())
                .build()
                .createClient(api);
    }

    // person-service, transaction-service, currency-rate-service and payment-service let in only a token with
    // the realm role SERVICE:
    // the service account token of individuals-api, the one KeycloakClient already caches for the Admin API
    private static ExchangeFilterFunction serviceToken(KeycloakClient keycloakClient) {
        return (request, next) -> keycloakClient.adminLogin()
                .map(token -> ClientRequest.from(request).headers(headers -> headers.setBearerAuth(token)).build())
                .flatMap(next::exchange);
    }

    private static ReactorClientHttpConnector connector(Duration responseTimeout) {
        return connector(CONNECT_TIMEOUT, responseTimeout);
    }

    private static ReactorClientHttpConnector connector(Duration connectTimeout, Duration responseTimeout) {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) connectTimeout.toMillis())
                .responseTimeout(responseTimeout);
        return new ReactorClientHttpConnector(httpClient);
    }
}
