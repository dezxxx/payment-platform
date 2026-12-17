package com.dezxxx.provider.unit.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.dezxxx.provider.config.EncryptionProperties;
import com.dezxxx.provider.config.WebhookDeliveryProperties;
import com.dezxxx.provider.crypto.WebhookSecretEncryptor;
import com.dezxxx.provider.crypto.WebhookSigner;
import com.dezxxx.provider.entity.Merchant;
import com.dezxxx.provider.entity.Webhook;
import com.dezxxx.provider.metrics.ProviderMetrics;
import com.dezxxx.provider.repository.WebhookRepository;
import com.dezxxx.provider.scheduler.WebhookDeliveryScheduler;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@ExtendWith(MockitoExtension.class)
@DisplayName("WebhookDeliveryScheduler: sign, send, mark the result, back off")
class WebhookDeliverySchedulerTest {

    private static final String URL = "http://merchant/webhook/transaction";

    private static final String PAYLOAD = "{\"uid\":\"1\",\"status\":\"SUCCESS\"}";

    private static final String WEBHOOK_SECRET = "whsec_test";

    private static final WebhookDeliveryProperties PROPERTIES = new WebhookDeliveryProperties(50,
            Duration.ofSeconds(30), 5, Duration.ofSeconds(10), Duration.ofSeconds(80),
            Duration.ofSeconds(2), Duration.ofSeconds(5));

    @Mock
    private WebhookRepository webhookRepository;

    @Mock
    private ProviderMetrics metrics;

    @Mock
    private TransactionTemplate transactionTemplate;

    private final WebhookSigner signer = new WebhookSigner();

    private final WebhookSecretEncryptor encryptor = new WebhookSecretEncryptor(
            new EncryptionProperties("encryption-password", "0123456789abcdef0123456789abcdef"));

    private CircuitBreakerRegistry breakers;

    private MockRestServiceServer merchant;

    private WebhookDeliveryScheduler scheduler;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        merchant = MockRestServiceServer.bindTo(builder).build();
        breakers = CircuitBreakerRegistry.of(Map.of("webhook-delivery", CircuitBreakerConfig.ofDefaults()));
        scheduler = new WebhookDeliveryScheduler(webhookRepository, signer, encryptor, breakers, metrics,
                PROPERTIES, builder.build(), transactionTemplate);
        when(transactionTemplate.execute(any())).thenAnswer(
                invocation -> invocation.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    }

    @Test
    @DisplayName("given a due webhook, when delivering, then POST of the stored payload with the send time and the HMAC of \"timestamp.body\" by the merchant's secret, the row marked delivered and the counter increased")
    void deliversSignedPayload() {
        // given
        Webhook webhook = dueWebhook(7L, 0, encryptor.encrypt(WEBHOOK_SECRET));
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(webhook));
        AtomicReference<HttpHeaders> sent = new AtomicReference<>();
        merchant.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(PAYLOAD))
                .andExpect(request -> sent.set(request.getHeaders()))
                .andRespond(withSuccess());

        // when
        long before = Instant.now().getEpochSecond();
        scheduler.deliverDueWebhooks();

        // then
        merchant.verify();
        long timestamp = Long.parseLong(sent.get().getFirst("X-Webhook-Timestamp"));
        assertThat(timestamp).isBetween(before, Instant.now().getEpochSecond());
        assertThat(sent.get().getFirst("X-Webhook-Signature")).isEqualTo(
                signer.signTimestampedBody(WEBHOOK_SECRET, timestamp, PAYLOAD.getBytes(StandardCharsets.UTF_8)));
        verify(webhookRepository).markDelivered(eq(7L), any(Instant.class));
        verify(metrics).webhookDelivered();
        verify(webhookRepository, never()).markFailed(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("given due webhooks, when claiming them, then each gets next_attempt_at = now + lease so another instance skips it")
    void leasesClaimedRows() {
        // given
        Webhook webhook = dueWebhook(7L, 0, encryptor.encrypt(WEBHOOK_SECRET));
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(webhook));
        merchant.expect(requestTo(URL)).andRespond(withSuccess());

        // when
        Instant before = Instant.now();
        scheduler.deliverDueWebhooks();

        // then
        assertThat(webhook.getNextAttemptAt()).isCloseTo(before.plusSeconds(30), within(1, ChronoUnit.SECONDS));
    }

    @Test
    @DisplayName("given a webhook with 2 failed attempts, when the merchant answers 500, then markFailed with the error and the next try in 40 s")
    void backsOffAfterMerchantError() {
        // given
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(dueWebhook(7L, 2, encryptor.encrypt(WEBHOOK_SECRET))));
        merchant.expect(requestTo(URL)).andRespond(withServerError());

        // when
        Instant before = Instant.now();
        scheduler.deliverDueWebhooks();

        // then
        ArgumentCaptor<String> error = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Instant> next = ArgumentCaptor.forClass(Instant.class);
        verify(webhookRepository).markFailed(eq(7L), error.capture(), next.capture());
        assertThat(error.getValue()).contains("500");
        assertThat(next.getValue()).isCloseTo(before.plusSeconds(40), within(1, ChronoUnit.SECONDS));
        verify(metrics).webhookDeliveryFailed();
        verify(webhookRepository, never()).markDelivered(anyLong(), any());
    }

    @Test
    @DisplayName("given the merchant answers 302 with a Location, when delivering, then markFailed with the code and the address, never markDelivered, and the redirect is not followed")
    void redirectIsNotDelivery() {
        // given
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(dueWebhook(7L, 0, encryptor.encrypt(WEBHOOK_SECRET))));
        merchant.expect(requestTo(URL))
                .andRespond(withStatus(HttpStatus.FOUND).location(URI.create("https://merchant/moved")));

        // when
        scheduler.deliverDueWebhooks();

        // then
        merchant.verify();
        verify(webhookRepository).markFailed(eq(7L),
                eq("The receiver answered 302, Location: https://merchant/moved"), any(Instant.class));
        verify(webhookRepository, never()).markDelivered(anyLong(), any());
        verify(metrics).webhookDeliveryFailed();
    }

    @Test
    @DisplayName("given a webhook with 30 failed attempts, when it fails again, then the next try is capped at max-retry-delay 80 s")
    void capsBackoff() {
        // given
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(dueWebhook(7L, 30, encryptor.encrypt(WEBHOOK_SECRET))));
        merchant.expect(requestTo(URL)).andRespond(withServerError());

        // when
        Instant before = Instant.now();
        scheduler.deliverDueWebhooks();

        // then
        ArgumentCaptor<Instant> next = ArgumentCaptor.forClass(Instant.class);
        verify(webhookRepository).markFailed(eq(7L), anyString(), next.capture());
        assertThat(next.getValue()).isCloseTo(before.plusSeconds(80), within(1, ChronoUnit.SECONDS));
    }

    @Test
    @DisplayName("given an error text of 600 characters, when the delivery fails, then last_error is cut to 500: VARCHAR(500) must not fail the UPDATE")
    void cutsLongErrorText() {
        // given
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(dueWebhook(7L, 0, encryptor.encrypt(WEBHOOK_SECRET))));
        merchant.expect(requestTo(URL)).andRespond(request -> {
            throw new ResourceAccessException("x".repeat(600));
        });

        // when
        scheduler.deliverDueWebhooks();

        // then
        ArgumentCaptor<String> error = ArgumentCaptor.forClass(String.class);
        verify(webhookRepository).markFailed(eq(7L), error.capture(), any());
        assertThat(error.getValue()).hasSize(500);
    }

    @Test
    @DisplayName("given a secret that does not decrypt, when delivering, then nothing is sent and the attempt is marked failed")
    void marksFailedWhenSecretDoesNotDecrypt() {
        // given
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(dueWebhook(7L, 0, new byte[] {1, 2, 3})));

        // when
        scheduler.deliverDueWebhooks();

        // then
        merchant.verify();
        verify(webhookRepository).markFailed(eq(7L), anyString(), any());
        verify(metrics).webhookDeliveryFailed();
    }

    @Test
    @DisplayName("given the merchant's breaker is open, when delivering, then nothing is sent and nothing is marked: the row waits out its lease")
    void waitsWhileBreakerIsOpen() {
        // given
        when(webhookRepository.lockDueOutbound(50, 5)).thenReturn(List.of(dueWebhook(7L, 0, encryptor.encrypt(WEBHOOK_SECRET))));
        breakers.circuitBreaker("m_shop", "webhook-delivery").transitionToOpenState();

        // when
        scheduler.deliverDueWebhooks();

        // then
        merchant.verify();
        verify(webhookRepository, never()).markFailed(anyLong(), anyString(), any());
        verify(webhookRepository, never()).markDelivered(anyLong(), any());
    }

    private static Webhook dueWebhook(Long id, int attempts, byte[] webhookSecretEncrypted) {
        Merchant merchant = new Merchant();
        merchant.setLogin("m_shop");
        merchant.setWebhookSecretEncrypted(webhookSecretEncrypted);
        Webhook webhook = new Webhook();
        webhook.setId(id);
        webhook.setMerchant(merchant);
        webhook.setNotificationUrl(URL);
        webhook.setPayload(PAYLOAD);
        webhook.setAttempts(attempts);
        return webhook;
    }
}
