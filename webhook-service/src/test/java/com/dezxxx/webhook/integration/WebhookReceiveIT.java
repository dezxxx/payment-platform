package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.transaction.event.DepositCompleted;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.WithdrawalFailed;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("bank → Kafka: a signed webhook becomes an outcome in Kafka, 200 only after Kafka confirmed it")
class WebhookReceiveIT extends IntegrationTest {

    private static final Duration QUIET = Duration.ofSeconds(3);

    @Test
    @DisplayName("given a signed SUCCESS of a transaction, when the bank sends it, then 200 and DepositCompleted with our ids")
    void successBecomesDepositCompleted() {
        // given
        UUID transactionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String body = statusUpdate("SUCCESS", transactionId, userId);

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isOk();
        DepositCompleted completed = (DepositCompleted) firstMessage(EventTopics.DEPOSIT_COMPLETED,
                transactionId.toString()).value();
        assertThat(completed.getUserId()).isEqualTo(userId);
    }


    @Test
    @DisplayName("given a signed FAILED of a payout with a reason, when the bank sends it, then 200 and WithdrawalFailed with that reason")
    void failedPayoutBecomesWithdrawalFailed() {
        // given
        UUID transactionId = UUID.randomUUID();
        String body = "{\"id\":\"" + UUID.randomUUID() + "\",\"status\":\"FAILED\",\"reason\":\"ACCOUNT_CLOSED\","
                + "\"externalId\":\"" + transactionId + "\",\"metadata\":{\"userId\":\"" + UUID.randomUUID() + "\"}}";

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/payout", body, bankSignature(body));

        // then
        response.expectStatus().isOk();
        WithdrawalFailed failed = (WithdrawalFailed) firstMessage(EventTopics.WITHDRAWAL_FAILED,
                transactionId.toString()).value();
        assertThat(failed.getFailureReason()).isEqualTo("ACCOUNT_CLOSED");
    }

    @Test
    @DisplayName("given a webhook signed with another secret, when it is sent, then 401 UNAUTHORIZED, nothing in Kafka and the rejection counted")
    void wrongSignatureIsRefused() {
        // given
        UUID transactionId = UUID.randomUUID();
        String body = statusUpdate("SUCCESS", transactionId, UUID.randomUUID());
        double rejectedBefore = counted("webhook.rejected", "reason", "signature");

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, "0".repeat(64));

        // then
        response.expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error").isEqualTo("UNAUTHORIZED");
        assertThat(noMessage(EventTopics.DEPOSIT_COMPLETED, transactionId.toString(), QUIET)).isTrue();
        assertThat(counted("webhook.rejected", "reason", "signature")).isEqualTo(rejectedBefore + 1);
    }

    @Test
    @DisplayName("given a signed webhook without metadata, when it is sent, then 400 VALIDATION_ERROR naming metadata.userId")
    void webhookWithoutUserIsRefused() {
        // given
        String body = "{\"id\":\"" + UUID.randomUUID() + "\",\"status\":\"SUCCESS\",\"externalId\":\""
                + UUID.randomUUID() + "\"}";

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").value(message -> assertThat((String) message).startsWith("metadata.userId"));
    }

    @Test
    @DisplayName("given a signed webhook without status, when it is sent, then 400 VALIDATION_ERROR naming status: a missing status is never taken as FAILED")
    void webhookWithoutStatusIsRefused() {
        // given
        String body = "{\"id\":\"" + UUID.randomUUID() + "\",\"externalId\":\"" + UUID.randomUUID()
                + "\",\"metadata\":{\"userId\":\"" + UUID.randomUUID() + "\"}}";

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").value(message -> assertThat((String) message).contains("status"));
    }

    @Test
    @DisplayName("given a signed webhook with an unknown status, when it is sent, then 400 VALIDATION_ERROR")
    void unknownStatusIsRefused() {
        // given
        String body = statusUpdate("DONE", UUID.randomUUID(), UUID.randomUUID());

        // when
        RestTestClient.ResponseSpec response = sendWebhook("/webhook/transaction", body, bankSignature(body));

        // then
        response.expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("VALIDATION_ERROR");
    }

    @Test
    @DisplayName("given Kafka does not answer, when a signed webhook comes, then 503 SERVICE_UNAVAILABLE: the bank keeps it and sends again")
    void kafkaDownAnswers503() {
        // given
        String body = statusUpdate("SUCCESS", UUID.randomUUID(), UUID.randomUUID());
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
    }

    @Test
    @DisplayName("given a path other than /webhook/*, when it is called, then 403: only the webhooks and the infrastructure are open")
    void otherPathsAreClosed() {
        // when, then
        client.get().uri("/api/v1/anything").exchange().expectStatus().isForbidden();
    }

    private RestTestClient.ResponseSpec sendWebhook(String path, String body, String signature) {
        return client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Signature", signature)
                .body(body)
                .exchange();
    }

    private static String statusUpdate(String status, UUID transactionId, UUID userId) {
        return "{\"id\":\"" + UUID.randomUUID() + "\",\"status\":\"" + status + "\",\"externalId\":\""
                + transactionId + "\",\"metadata\":{\"userId\":\"" + userId + "\"}}";
    }
}
