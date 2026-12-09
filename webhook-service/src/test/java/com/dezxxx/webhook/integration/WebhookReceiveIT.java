package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.event.EventTopics;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.time.Duration;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("provider → Kafka: a signed notification becomes PaymentStatusUpdated, 200 only after Kafka confirmed it")
class WebhookReceiveIT extends IntegrationTest {

    private static final Duration QUIET = Duration.ofSeconds(3);

    @Test
    @DisplayName("given a signed SUCCESS of a deposit, when the provider sends it, then 200 and PaymentStatusUpdated SUCCESS keyed by the paymentKey")
    void successBecomesPaymentStatusUpdated() {
        // given
        UUID paymentKey = UUID.randomUUID();
        UUID providerOperationId = UUID.randomUUID();
        String body = statusUpdate(providerOperationId, "SUCCESS", paymentKey, null);
        double publishedBefore = counted("webhook.outcomes.published", "operation", "deposit", "status", "SUCCESS");

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isOk();
        GenericRecord event = firstMessage(EventTopics.PAYMENT_STATUS_UPDATED, paymentKey.toString()).value();
        assertThat(event.get("paymentKey").toString()).isEqualTo(paymentKey.toString());
        assertThat(event.get("providerPaymentId").toString()).isEqualTo(providerOperationId.toString());
        assertThat(event.get("status").toString()).isEqualTo("SUCCESS");
        assertThat(event.get("reason")).isNull();
        assertThat(event.get("eventId")).isNotNull();
        assertThat(counted("webhook.outcomes.published", "operation", "deposit", "status", "SUCCESS"))
                .isEqualTo(publishedBefore + 1);
    }

    @Test
    @DisplayName("given a signed FAILED of a payout with a reason, when the provider sends it, then 200 and PaymentStatusUpdated FAILED with that reason")
    void failedPayoutKeepsItsReason() {
        // given
        UUID paymentKey = UUID.randomUUID();
        String body = statusUpdate(UUID.randomUUID(), "FAILED", paymentKey, "ACCOUNT_CLOSED");

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/payout", body, bankSignature(body));

        // then
        response.expectStatus().isOk();
        GenericRecord event = firstMessage(EventTopics.PAYMENT_STATUS_UPDATED, paymentKey.toString()).value();
        assertThat(event.get("status").toString()).isEqualTo("FAILED");
        assertThat(event.get("reason").toString()).isEqualTo("ACCOUNT_CLOSED");
    }

    @Test
    @DisplayName("given a notification signed with another secret, when it is sent, then 401 UNAUTHORIZED, nothing in Kafka and the rejection counted")
    void wrongSignatureIsRefused() {
        // given
        UUID paymentKey = UUID.randomUUID();
        String body = statusUpdate(UUID.randomUUID(), "SUCCESS", paymentKey, null);
        double rejectedBefore = counted("webhook.rejected", "reason", "signature");

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, "0".repeat(64));

        // then
        response.expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error").isEqualTo("UNAUTHORIZED");
        assertThat(noMessage(EventTopics.PAYMENT_STATUS_UPDATED, paymentKey.toString(), QUIET)).isTrue();
        assertThat(counted("webhook.rejected", "reason", "signature")).isEqualTo(rejectedBefore + 1);
    }

    @Test
    @DisplayName("given a signed notification whose externalId is not a payment key, when it is sent, then 400 VALIDATION_ERROR naming externalId")
    void externalIdNotAPaymentKeyIsRefused() {
        // given
        String body = "{\"id\":\"" + UUID.randomUUID() + "\",\"status\":\"SUCCESS\",\"externalId\":\"order-42\"}";

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").value(message -> assertThat((String) message).startsWith("externalId"));
    }

    @Test
    @DisplayName("given a signed notification without status, when it is sent, then 400 VALIDATION_ERROR naming status: a missing status is never taken as FAILED")
    void notificationWithoutStatusIsRefused() {
        // given
        String body = "{\"id\":\"" + UUID.randomUUID() + "\",\"externalId\":\"" + UUID.randomUUID() + "\"}";

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").value(message -> assertThat((String) message).contains("status"));
    }

    @Test
    @DisplayName("given a signed notification with an unknown status, when it is sent, then 400 VALIDATION_ERROR")
    void unknownStatusIsRefused() {
        // given
        String body = statusUpdate(UUID.randomUUID(), "DONE", UUID.randomUUID(), null);

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("VALIDATION_ERROR");
    }

    @Test
    @DisplayName("given Kafka does not answer, when a signed notification comes, then 503 SERVICE_UNAVAILABLE and counted: the provider keeps it and sends again")
    void kafkaDownAnswers503() {
        // given
        String body = statusUpdate(UUID.randomUUID(), "SUCCESS", UUID.randomUUID(), null);
        double notPublishedBefore = counted("webhook.outcomes.not.published", "operation", "deposit");
        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();

        // when
        RestTestClient.ResponseSpec response;
        try {
            response = sendWebhook("/webhook/transaction", body, bankSignature(body));
        } finally {
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }

        // then
        response.expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(counted("webhook.outcomes.not.published", "operation", "deposit"))
                .isEqualTo(notPublishedBefore + 1);
    }

    @Test
    @DisplayName("given a path other than /webhook/*, when it is called, then 403: only the webhooks and the infrastructure are open")
    void otherPathsAreClosed() {
        // when, then
        client.get().uri("/api/v1/anything").exchange().expectStatus().isForbidden();
    }
}
