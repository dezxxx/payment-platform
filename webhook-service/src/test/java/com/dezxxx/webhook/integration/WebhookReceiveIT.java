package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("Receiving notifications from the provider")
class WebhookReceiveIT extends IntegrationTest {

    @Test
    @DisplayName("A signed notification is saved together with its event")
    void storesNotificationAndQueuesEvent() {
        // given
        UUID eventId = UUID.randomUUID();
        UUID externalId = UUID.randomUUID();
        UUID transactionUid = UUID.randomUUID();
        String body = notification(eventId, externalId, transactionUid, "FAILED", "Card declined");
        double acceptedBefore = counted("webhook.received", "provider", "fake-payment-provider", "result", "accepted");

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk().expectBody().isEmpty();
        Map<String, Object> row = jdbc.queryForMap("SELECT provider, provider_event_id, type, external_id,"
                + " transaction_uid, status, reason, occurred_at, payload FROM provider_callbacks");
        assertThat(row.get("provider")).isEqualTo("fake-payment-provider");
        assertThat(row.get("provider_event_id")).isEqualTo(eventId);
        assertThat(row.get("type")).isEqualTo("PAYMENT");
        assertThat(row.get("external_id")).isEqualTo(externalId);
        assertThat(row.get("transaction_uid")).isEqualTo(transactionUid);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("Card declined");
        assertThat(row.get("payload")).isEqualTo(body);
        Map<String, Object> outbox = jdbc.queryForMap("SELECT topic, event_key, traceparent FROM outbox_events");
        assertThat(outbox.get("topic")).isEqualTo("payment.status.updated");
        assertThat(outbox.get("event_key")).isEqualTo(transactionUid.toString());
        assertThat(outbox.get("traceparent")).isNotNull();
        assertThat(counted("webhook.received", "provider", "fake-payment-provider", "result", "accepted"))
                .isEqualTo(acceptedBefore + 1);
    }

    @Test
    @DisplayName("A repeated notification is answered 200 and saves nothing new")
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
    @DisplayName("Two deliveries of one notification at the same moment save one event")
    void simultaneousDeliveriesStoreOneEvent() throws SQLException, ExecutionException, InterruptedException {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        double acceptedBefore = counted("webhook.received", "provider", "fake-payment-provider", "result", "accepted");
        double duplicateBefore = counted("webhook.received", "provider", "fake-payment-provider", "result", "duplicate");

        // when: the table lock holds both INSERTs until the two requests are waiting on it
        try (ExecutorService provider = Executors.newFixedThreadPool(2);
             Connection holder = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                     POSTGRES.getPassword());
             Statement lock = holder.createStatement()) {
            holder.setAutoCommit(false);
            lock.execute("LOCK TABLE provider_callbacks IN SHARE MODE");
            Future<RestTestClient.ResponseSpec> first = provider.submit(() -> sendSigned(WEBHOOK_PATH, body));
            Future<RestTestClient.ResponseSpec> second = provider.submit(() -> sendSigned(WEBHOOK_PATH, body));
            await().pollInterval(Duration.ofMillis(50)).until(() -> insertsWaiting() == 2);
            holder.commit();

            // then
            first.get().expectStatus().isOk();
            second.get().expectStatus().isOk();
        }
        assertThat(rows("provider_callbacks")).isEqualTo(1);
        assertThat(rows("outbox_events")).isEqualTo(1);
        assertThat(counted("webhook.received", "provider", "fake-payment-provider", "result", "accepted"))
                .isEqualTo(acceptedBefore + 1);
        assertThat(counted("webhook.received", "provider", "fake-payment-provider", "result", "duplicate"))
                .isEqualTo(duplicateBefore + 1);
    }

    @Test
    @DisplayName("A signed empty body is kept for support, no event is created")
    void keepsEmptyBody() {
        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, "");

        // then
        response.expectStatus().isOk();
        Map<String, Object> row = jdbc.queryForMap("SELECT provider, cause, payload FROM unknown_callbacks");
        assertThat(row).containsEntry("provider", "fake-payment-provider")
                .containsEntry("cause", "MALFORMED_JSON")
                .containsEntry("payload", "");
        assertThat(rows("outbox_events")).isZero();
    }

    @Test
    @DisplayName("A reason of 255 characters is saved as usual")
    void storesLongestReason() {
        // given
        String reason = "x".repeat(255);
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "FAILED", reason);

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk();
        assertThat(jdbc.queryForObject("SELECT reason FROM provider_callbacks", String.class)).isEqualTo(reason);
        assertThat(rows("outbox_events")).isEqualTo(1);
        assertThat(rows("unknown_callbacks")).isZero();
    }

    @Test
    @DisplayName("A reason of 256 characters is kept for support, no event is created")
    void keepsTooLongReason() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "FAILED", "x".repeat(256));

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk();
        assertThat(jdbc.queryForObject("SELECT cause FROM unknown_callbacks", String.class)).isEqualTo("UNKNOWN_VALUE");
        assertThat(rows("provider_callbacks")).isZero();
        assertThat(rows("outbox_events")).isZero();
    }

    @Test
    @DisplayName("A signed body that is not JSON is kept for support, no event is created")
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
    @DisplayName("A notification whose transaction id is not a UUID is kept for support")
    void keepsUnknownValue() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null)
                .replaceFirst("\"transactionUid\":\"[^\"]+\"", "\"transactionUid\":\"order-1\"");

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk();
        assertThat(jdbc.queryForObject("SELECT cause FROM unknown_callbacks", String.class)).isEqualTo("UNKNOWN_VALUE");
    }

    @Test
    @DisplayName("A transactionUid of 1-1-1-1-1 is kept for support as it came, no event is created")
    void keepsTransactionUidNotInFullFormat() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null)
                .replaceFirst("\"transactionUid\":\"[^\"]+\"", "\"transactionUid\":\"1-1-1-1-1\"");

        // when
        RestTestClient.ResponseSpec response = sendSigned(WEBHOOK_PATH, body);

        // then
        response.expectStatus().isOk();
        Map<String, Object> row = jdbc.queryForMap("SELECT cause, payload FROM unknown_callbacks");
        assertThat(row).containsEntry("cause", "UNKNOWN_VALUE").containsEntry("payload", body);
        assertThat(rows("provider_callbacks")).isZero();
        assertThat(rows("outbox_events")).isZero();
    }

    @Test
    @DisplayName("A request with a wrong signature is rejected with 401 and not saved")
    void refusesWrongSignature() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        double rejectedBefore = counted("webhook.rejected", "provider", "fake-payment-provider", "cause", "signature");

        // when
        RestTestClient.ResponseSpec response = send(WEBHOOK_PATH, body, String.valueOf(Instant.now().getEpochSecond()),
                "0".repeat(64));

        // then
        response.expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("SIGNATURE_INVALID")
                .jsonPath("$.instance").isEqualTo(WEBHOOK_PATH)
                .jsonPath("$.traceId").isNotEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM unknown_callbacks", Integer.class)).isZero();
        assertThat(counted("webhook.rejected", "provider", "fake-payment-provider", "cause", "signature"))
                .isEqualTo(rejectedBefore + 1);
    }

    @Test
    @DisplayName("The same JSON with other spaces is rejected with 401")
    void refusesSameJsonWithOtherSpaces() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        String timestamp = String.valueOf(Instant.now().getEpochSecond());

        // when
        RestTestClient.ResponseSpec response = send(WEBHOOK_PATH, body.replace("\":", "\": "), timestamp,
                providerSignature(timestamp, body));

        // then
        response.expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("SIGNATURE_INVALID");
        assertThat(rows("provider_callbacks")).isZero();
        assertThat(rows("unknown_callbacks")).isZero();
    }

    @Test
    @DisplayName("A notification signed 10 minutes ago is rejected with 401")
    void refusesOldTimestamp() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        String old = String.valueOf(Instant.now().minusSeconds(600).getEpochSecond());

        // when
        RestTestClient.ResponseSpec response = send(WEBHOOK_PATH, body, old, providerSignature(old, body));

        // then
        response.expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("TIMESTAMP_OUT_OF_RANGE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isZero();
    }

    @Test
    @DisplayName("A signed body sent as a form is saved byte for byte")
    void keepsSignedBytesWhateverContentType() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);
        String timestamp = String.valueOf(Instant.now().getEpochSecond());

        // when
        RestTestClient.ResponseSpec response = client.post().uri(WEBHOOK_PATH)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-Webhook-Timestamp", timestamp)
                .header("X-Webhook-Signature", providerSignature(timestamp, body))
                .body(body.getBytes(StandardCharsets.UTF_8))
                .exchange();

        // then
        response.expectStatus().isOk();
        assertThat(rows("unknown_callbacks")).isZero();
        assertThat(jdbc.queryForObject("SELECT payload FROM provider_callbacks", String.class)).isEqualTo(body);
        assertThat(rows("outbox_events")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "//", "/extra", ";a=b", "%2F", "%00", "/../fake-payment-provider"})
    @DisplayName("An unsigned request cannot get around the signature check by changing the path")
    void refusesOtherSpellingsOfPath(String ending) {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);

        // when
        int status = statusOfRawPath(WEBHOOK_PATH + ending, body);

        // then
        assertThat(status).isBetween(400, 499);
        assertThat(rows("provider_callbacks")).isZero();
        assertThat(rows("unknown_callbacks")).isZero();
    }

    @Test
    @DisplayName("An unknown provider is rejected with 404")
    void refusesUnknownProvider() {
        // given
        String body = notification(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SUCCESS", null);

        // when, then
        sendSigned("/api/v1/webhooks/other-bank", body).expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("PROVIDER_NOT_FOUND");
    }

    @Test
    @DisplayName("A body over 64 KB is rejected with 413")
    void refusesLargeBody() {
        // given
        String body = "x".repeat(64 * 1024 + 1);

        // when, then
        sendSigned(WEBHOOK_PATH, body).expectStatus().isEqualTo(413)
                .expectBody().jsonPath("$.code").isEqualTo("PAYLOAD_TOO_LARGE");
    }

    @Test
    @DisplayName("When the database is down, the provider gets 503 and nothing is saved")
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
                .expectBody().jsonPath("$.code").isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_callbacks", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Every other path is closed with 403")
    void otherPathsAreClosed() {
        // when, then
        client.get().uri("/api/v1/anything").exchange().expectStatus().isForbidden();
    }

    // a raw socket: an HTTP client would normalise the path before sending it
    private int statusOfRawPath(String path, String body) {
        try (Socket socket = new Socket("localhost", port)) {
            socket.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body)
                    .getBytes(StandardCharsets.UTF_8));
            String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.UTF_8)).readLine();
            return Integer.parseInt(statusLine.split(" ")[1]);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private int rows(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private int insertsWaiting() {
        return jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted"
                + " AND relation = 'provider_callbacks'::regclass", Integer.class);
    }
}
