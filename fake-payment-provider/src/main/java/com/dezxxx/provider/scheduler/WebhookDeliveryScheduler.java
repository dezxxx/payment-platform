package com.dezxxx.provider.scheduler;

import com.dezxxx.provider.config.WebhookDeliveryProperties;
import com.dezxxx.provider.crypto.WebhookSecretEncryptor;
import com.dezxxx.provider.crypto.WebhookSigner;
import com.dezxxx.provider.entity.Webhook;
import com.dezxxx.provider.entity.WebhookEventType;
import com.dezxxx.provider.exception.WebhookNotAcceptedException;
import com.dezxxx.provider.metrics.ProviderMetrics;
import com.dezxxx.provider.repository.WebhookRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

// outbox delivery: rows are taken in a short DB transaction, the HTTP call runs outside any transaction
@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookDeliveryScheduler {

    private static final String TIMESTAMP_HEADER = "X-Webhook-Timestamp";
    private static final String SIGNATURE_HEADER = "X-Webhook-Signature";
    private static final String BREAKER_CONFIG = "webhook-delivery";
    private static final int LAST_ERROR_MAX_LENGTH = 500;
    private static final int MAX_BACKOFF_DOUBLINGS = 20;

    private final WebhookRepository webhookRepository;
    private final WebhookSigner webhookSigner;
    private final WebhookSecretEncryptor webhookSecretEncryptor;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final ProviderMetrics metrics;
    private final WebhookDeliveryProperties properties;
    private final RestClient webhookRestClient;
    private final TransactionTemplate transactionTemplate;

    @Scheduled(fixedDelayString = "${provider.webhook.delivery-interval}")
    public void deliverDueWebhooks() {
        List<Delivery> due = transactionTemplate.execute(status -> claimDueWebhooks());
        if (due != null) {
            due.forEach(this::deliver);
        }
    }

    // the lease hides the taken rows from other instances; a crash before the result makes them due again
    private List<Delivery> claimDueWebhooks() {
        Instant leaseUntil = Instant.now().plus(properties.lease());
        return webhookRepository.lockDueOutbound(properties.batchSize(), properties.maxAttempts()).stream()
                .map(webhook -> {
                    webhook.setNextAttemptAt(leaseUntil);
                    return Delivery.of(webhook);
                })
                .toList();
    }

    private void deliver(Delivery delivery) {
        byte[] body = delivery.payload().getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();
        String signature;
        try {
            signature = webhookSigner.signTimestampedBody(
                    webhookSecretEncryptor.decrypt(delivery.webhookSecretEncrypted()), timestamp, body);
        } catch (RuntimeException ex) {
            log.error("Webhook {} (event {}, {}) not signed: {}", delivery.id(), delivery.eventId(),
                    delivery.eventType(), ex.getMessage(), ex);
            recordFailure(delivery, ex);
            return;
        }

        CircuitBreaker breaker = circuitBreakerRegistry.circuitBreaker(delivery.merchantLogin(), BREAKER_CONFIG);
        if (!breaker.tryAcquirePermission()) {
            log.debug("Webhook {} waits: the breaker of merchant {} is open", delivery.id(), delivery.merchantLogin());
            return;
        }
        postThroughBreaker(delivery, body, timestamp, signature, breaker);
    }

    private void postThroughBreaker(Delivery delivery, byte[] body, long timestamp, String signature,
                                    CircuitBreaker breaker) {
        long start = System.nanoTime();
        try {
            webhookRestClient.post()
                    .uri(delivery.notificationUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(TIMESTAMP_HEADER, String.valueOf(timestamp))
                    .header(SIGNATURE_HEADER, signature)
                    .body(body)
                    .retrieve()
                    // only 4xx and 5xx throw by default; a redirect is not followed for POST and is not a delivery,
                    // and the signed body never goes to an address taken from a foreign answer
                    .onStatus(status -> !status.is2xxSuccessful(), (request, response) -> {
                        throw new WebhookNotAcceptedException(response.getStatusCode(),
                                response.getHeaders().getLocation());
                    })
                    .toBodilessEntity();
            breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            webhookRepository.markDelivered(delivery.id(), Instant.now());
            metrics.webhookDelivered();
            log.info("Webhook {} (event {}, {}) delivered to merchant {}", delivery.id(), delivery.eventId(),
                    delivery.eventType(), delivery.merchantLogin());
        } catch (RuntimeException ex) {
            // not only HTTP errors: a stored address that does not parse fails in uri(), and an exception leaving
            // the loop would stop the rest of the batch
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, ex);
            log.warn("Webhook {} (event {}, {}) to merchant {} failed: {}", delivery.id(), delivery.eventId(),
                    delivery.eventType(), delivery.merchantLogin(), ex.getMessage());
            recordFailure(delivery, ex);
        }
    }

    private void recordFailure(Delivery delivery, RuntimeException ex) {
        int attempts = delivery.attempts() + 1;
        webhookRepository.markFailed(delivery.id(), lastError(ex), Instant.now().plus(backoff(attempts)));
        metrics.webhookDeliveryFailed();
        if (attempts >= properties.maxAttempts()) {
            log.error("Webhook {} (event {}, {}) to merchant {} not delivered after {} attempts, no more tries: {}",
                    delivery.id(), delivery.eventId(), delivery.eventType(), delivery.merchantLogin(), attempts,
                    lastError(ex));
        }
    }

    // 10 s, 20 s, 40 s, 80 s, never above max-retry-delay
    private Duration backoff(int attempts) {
        Duration delay = properties.firstRetryDelay()
                .multipliedBy(1L << Math.min(attempts - 1, MAX_BACKOFF_DOUBLINGS));
        return delay.compareTo(properties.maxRetryDelay()) > 0 ? properties.maxRetryDelay() : delay;
    }

    // last_error is VARCHAR(500): a longer text would fail the UPDATE of the attempt itself
    private static String lastError(RuntimeException ex) {
        String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        return message.length() > LAST_ERROR_MAX_LENGTH ? message.substring(0, LAST_ERROR_MAX_LENGTH) : message;
    }

    // eventId is the notification's id the receiver stores too, so one id finds the webhook on both sides
    private record Delivery(Long id, UUID eventId, WebhookEventType eventType, String merchantLogin,
                            byte[] webhookSecretEncrypted, String notificationUrl, String payload, int attempts) {

        static Delivery of(Webhook webhook) {
            return new Delivery(webhook.getId(), webhook.getEventId(), webhook.getEventType(),
                    webhook.getMerchant().getLogin(), webhook.getMerchant().getWebhookSecretEncrypted(),
                    webhook.getNotificationUrl(), webhook.getPayload(), webhook.getAttempts());
        }
    }
}
