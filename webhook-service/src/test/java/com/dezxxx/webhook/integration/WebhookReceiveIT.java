package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("provider → webhook-service: checks first, then the notification and its event in one DB transaction")
class WebhookReceiveIT extends IntegrationTest {

    @Test
    @DisplayName("given a signed FAILED notification, when the provider sends it, then 200, a provider_callbacks row with every field and one outbox row keyed by the paymentKey")
    void storesNotificationAndQueuesEvent() {
        // given
        UUID eventId = UUID.randomUUID();
        UUID providerPaymentId = UUID.randomUUID();
        UUID paymentKey = UUID.randomUUID();
        String body = notification(eventId, providerPaymentId, paymentKey, "FAILED", "Card declined");
        double acceptedBefore = counted("webhook.received", "provider", "fake-payment-provider", "result", "accepted");

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk().expectBody().isEmpty();
        Map<String, Object> row = jdbc.queryForMap("SELECT provider, provider_event_id, type, provider_payment_id,"
                + " payment_key, status, reason, occurred_at, payload FROM provider_callbacks");
        assertThat(row.get("provider")).isEqualTo("fake-payment-provider");
        assertThat(row.get("provider_event_id")).isEqualTo(eventId);
        assertThat(row.get("type")).isEqualTo("PAYMENT");
        assertThat(row.get("provider_payment_id")).isEqualTo(providerPaymentId);
        assertThat(row.get("payment_key")).isEqualTo(paymentKey);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("Card declined");
        assertThat(row.get("payload")).isEqualTo(body);
        Map<String, Object> outbox = jdbc.queryForMap("SELECT topic, event_key, traceparent FROM outbox_events");
        assertThat(outbox.get("topic")).isEqualTo("payment.status.updated");
        assertThat(outbox.get("event_key")).isEqualTo(paymentKey.toString());
        assertThat(outbox.get("traceparent")).isNotNull();
        assertThat(counted("webhook.received", "provider", "fake-payment-provider", "result", "accepted"))
                .isEqualTo(acceptedBefore + 1);
    }

    @Test
    @DisplayName("given a notification stored already, when the provider resends it with a new timestamp and signature, then 200, still one row and one outbox row, the repeat counted")
    void resendWritesNothing() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        sendSigned(WEBHOOK_PATH, body).expectStatus().isOk();
        double duplicateBefore = counted("webhook.received", "provider", "fake-payment-provider", "result", "duplicate");

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(1);
        assertThat(counted("webhook.received", "provider", "fake-payment-provider", "result", "duplicate"))
                .isEqualTo(duplicateBefore + 1);
    }

    @Test
    @DisplayName("given a signed body that is not JSON, when it is sent, then 200, an unknown_callbacks row MALFORMED_JSON and no event: five resends would bring the same bytes")
    void keepsMalformedBody() {
        // given
        String body = "{\"eventId\":";

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk();
        Map<String, Object> row = jdbc.queryForMap("SELECT provider, cause, payload FROM unknown_callbacks");
        assertThat(row.get("provider")).isEqualTo("fake-payment-provider");
        assertThat(row.get("cause")).isEqualTo("MALFORMED_JSON");
        assertThat(row.get("payload")).isEqualTo(body);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isZero();
    }

    @Test
    @DisplayName("given a signed notification whose externalId is not a payment key, when it is sent, then 200 and an unknown_callbacks row UNKNOWN_VALUE")
    void keepsUnknownValue() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null)
                .replaceFirst("\"externalId\":\"[^\"]+\"", "\"externalId\":\"order-1\"");

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk();
        assertThat(jdbc.queryForObject("SELECT cause FROM unknown_callbacks", String.class)).isEqualTo("UNKNOWN_VALUE");
    }

    @Test
    @DisplayName("given a notification signed with another secret, when it is sent, then 401 SIGNATURE_INVALID, nothing stored, the refusal counted")
    void refusesWrongSignature() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        double rejectedBefore = counted("webhook.rejected", "provider", "fake-payment-provider", "cause", "signature");

        // when
        RestTestClient.ResponseSpec response = send(WEBHOOK_PATH, body, String.valueOf(Instant.now().getEpochSecond()),
                "0".repeat(64));

        // then
        response.expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error").isEqualTo("SIGNATURE_INVALID")
                .jsonPath("$.instance").isEqualTo(WEBHOOK_PATH);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM unknown_callbacks", Integer.class)).isZero();
        assertThat(counted("webhook.rejected", "provider", "fake-payment-provider", "cause", "signature"))
                .isEqualTo(rejectedBefore + 1);
    }

    @Test
    @DisplayName("given a valid signature made 10 minutes ago, when it is sent, then 401 TIMESTAMP_OUT_OF_RANGE: a captured webhook cannot be replayed later")
    void refusesOldTimestamp() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        String old = String.valueOf(Instant.now().minusSeconds(600).getEpochSecond());

        // when
        RestTestClient.ResponseSpec response = send(WEBHOOK_PATH, body, old, providerSignature(old, body));

        // then
        response.expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error").isEqualTo("TIMESTAMP_OUT_OF_RANGE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isZero();
    }

    @Test
    @DisplayName("given a provider name with no settings, when it is called, then 404 PROVIDER_NOT_FOUND")
    void refusesUnknownProvider() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);

        // when, then
        sendSigned("/api/v1/webhooks/other-bank", body).expectStatus().isNotFound()
                .expectBody().jsonPath("$.error").isEqualTo("PROVIDER_NOT_FOUND");
    }

    @Test
    @DisplayName("given a body over 64 KB, when it is sent, then 413 PAYLOAD_TOO_LARGE before the signature is checked")
    void refusesLargeBody() {
        // given
        String body = "x".repeat(64 * 1024 + 1);

        // when, then
        sendSigned(WEBHOOK_PATH, body).expectStatus().isEqualTo(413)
                .expectBody().jsonPath("$.error").isEqualTo("PAYLOAD_TOO_LARGE");
    }

    @Test
    @DisplayName("given the database does not answer, when a signed notification comes, then 503 SERVICE_UNAVAILABLE and nothing stored: the provider sends it again")
    void databaseDownAnswers503() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        POSTGRES.getDockerClient().pauseContainerCmd(POSTGRES.getContainerId()).exec();

        // when
        RestTestClient.ResponseSpec response;
        try {
            response = sendSigned(WEBHOOK_PATH, body);
        } finally {
            POSTGRES.getDockerClient().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }

        // then
        response.expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isZero();
    }

    @Test
    @DisplayName("given a path other than /api/v1/webhooks/{provider}, when it is called, then 403: only the webhooks and the infrastructure are open")
    void otherPathsAreClosed() {
        // when, then
        client.get().uri("/api/v1/anything").exchange().expectStatus().isForbidden();
    }
}
