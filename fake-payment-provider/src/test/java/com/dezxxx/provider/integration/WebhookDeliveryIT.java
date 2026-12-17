package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.TransactionRequestDto;
import com.dezxxx.provider.api.model.TransactionRequestDto.MethodEnum;
import com.dezxxx.provider.crypto.WebhookSigner;
import com.dezxxx.provider.integration.support.FakeWebhookReceiver.ReceivedWebhook;
import com.dezxxx.provider.integration.support.IntegrationTest;
import com.dezxxx.provider.metrics.ProviderMetrics;
import com.dezxxx.provider.scheduler.WebhookDeliveryScheduler;
import com.dezxxx.provider.simulator.SimulatorScheduler;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

@DisplayName("Webhook delivery to the merchant's notificationUrl: signature, retries, breaker")
class WebhookDeliveryIT extends IntegrationTest {

    @Autowired
    private SimulatorScheduler simulator;

    @Autowired
    private WebhookDeliveryScheduler delivery;

    @Autowired
    private WebhookSigner webhookSigner;

    @Autowired
    private ProviderMetrics metrics;

    private MerchantCredentialsDto shop;

    @BeforeEach
    void registerMerchant() {
        shop = register("shop-1");
    }

    @Test
    @DisplayName("given a finished deposit, when the delivery runs, then the merchant gets the stored payload with its event id, the send time and the HMAC of \"timestamp.body\" by its webhook secret, and the row is delivered")
    void deliversSignedWebhook() {
        // given
        UUID id = finishedDeposit("order-100", depositRequest("order-100", "500.00", MethodEnum.CARD));
        String payload = jdbc.queryForObject("SELECT payload::text FROM webhooks", String.class);
        String eventId = jdbc.queryForObject("SELECT event_id::text FROM webhooks", String.class);
        double deliveredBefore = counterValue("provider.webhook.delivery.attempts", "result", "delivered");

        // when
        delivery.deliverDueWebhooks();

        // then
        List<ReceivedWebhook> received = FAKE_WEBHOOK_RECEIVER.received();
        assertThat(received).hasSize(1);
        assertThat(received.getFirst().path()).isEqualTo("/webhook/transaction");
        assertThat(received.getFirst().body()).isEqualTo(payload)
                .contains(id.toString(), "SUCCESS", "order-100", "PAYMENT", eventId);
        long timestamp = Long.parseLong(received.getFirst().timestamp());
        assertThat(received.getFirst().signature()).isEqualTo(webhookSigner.signTimestampedBody(
                shop.getWebhookSecret(), timestamp, payload.getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> row = jdbc.queryForMap("SELECT delivered, attempts, delivered_at IS NOT NULL AS stamped,"
                + " last_error FROM webhooks");
        assertThat(row.get("delivered")).isEqualTo(true);
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat(row.get("stamped")).isEqualTo(true);
        assertThat(row.get("last_error")).isNull();
        assertThat(counterValue("provider.webhook.delivery.attempts", "result", "delivered")).isEqualTo(deliveredBefore + 1);
    }

    @Test
    @DisplayName("given the merchant answers 500, when the delivery runs, then the row stays undelivered with attempt 1, the error and the next try in 10 s; the next due run delivers the same body with the same event id")
    void retriesAfterMerchantError() {
        // given
        finishedDeposit("order-100", depositRequest("order-100", "500.00", MethodEnum.CARD));
        FAKE_WEBHOOK_RECEIVER.willAnswer(500);
        double failedBefore = counterValue("provider.webhook.delivery.attempts", "result", "failed");

        // when
        Instant before = Instant.now();
        delivery.deliverDueWebhooks();

        // then
        Map<String, Object> row = jdbc.queryForMap("SELECT delivered, attempts, last_error, next_attempt_at FROM webhooks");
        assertThat(row.get("delivered")).isEqualTo(false);
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains("500");
        assertThat(nextAttempt(row)).isCloseTo(before.plusSeconds(10), within(1, ChronoUnit.SECONDS));
        assertThat(counterValue("provider.webhook.delivery.attempts", "result", "failed")).isEqualTo(failedBefore + 1);

        // when
        makeDue();
        delivery.deliverDueWebhooks();

        // then
        assertThat(jdbc.queryForObject("SELECT attempts FROM webhooks WHERE delivered", Integer.class)).isEqualTo(2);
        List<ReceivedWebhook> received = FAKE_WEBHOOK_RECEIVER.received();
        assertThat(received).hasSize(2);
        assertThat(received.get(1).body()).isEqualTo(received.get(0).body());
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 307})
    @DisplayName("given the merchant answers a redirect, when the delivery runs, then the row stays undelivered with the code and the Location, the next try is planned, and nothing goes to the redirect address")
    void redirectIsNotDelivery(int status) {
        // given
        finishedDeposit("order-100", depositRequest("order-100", "500.00", MethodEnum.CARD));
        FAKE_WEBHOOK_RECEIVER.willRedirect(status, FAKE_WEBHOOK_RECEIVER.url("/moved"));

        // when
        Instant before = Instant.now();
        delivery.deliverDueWebhooks();

        // then
        Map<String, Object> row = jdbc.queryForMap("SELECT delivered, attempts, last_error, next_attempt_at FROM webhooks");
        assertThat(row.get("delivered")).isEqualTo(false);
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains(String.valueOf(status), "/moved");
        assertThat(nextAttempt(row)).isCloseTo(before.plusSeconds(10), within(1, ChronoUnit.SECONDS));
        assertThat(FAKE_WEBHOOK_RECEIVER.received()).extracting(ReceivedWebhook::path)
                .containsExactly("/webhook/transaction");
    }

    @Test
    @DisplayName("given 3 failed attempts, when the 4th fails, then the next try is in 80 s; when the 5th fails, then the row stays undelivered with 5 attempts and the next run does not send it again")
    void stopsAfterMaxAttempts() {
        // given
        finishedDeposit("order-100", depositRequest("order-100", "500.00", MethodEnum.CARD));
        jdbc.update("UPDATE webhooks SET attempts = 3");
        FAKE_WEBHOOK_RECEIVER.willAnswer(500, 500);

        // when
        Instant before = Instant.now();
        delivery.deliverDueWebhooks();

        // then
        assertThat(nextAttempt()).isCloseTo(before.plusSeconds(80), within(1, ChronoUnit.SECONDS));

        // when
        makeDue();
        delivery.deliverDueWebhooks();
        makeDue();
        delivery.deliverDueWebhooks();

        // then
        Map<String, Object> row = jdbc.queryForMap("SELECT delivered, attempts FROM webhooks");
        assertThat(row.get("delivered")).isEqualTo(false);
        assertThat(row.get("attempts")).isEqualTo(5);
        assertThat(FAKE_WEBHOOK_RECEIVER.received()).hasSize(2);
    }

    @Test
    @DisplayName("given a stored address that does not parse first in the batch and a healthy merchant after it, when the delivery runs, then the healthy one is delivered and the broken one keeps its error and waits")
    void brokenAddressDoesNotStopBatch() {
        // given
        finishedDeposit("order-100", depositRequest("order-100", "500.00", MethodEnum.CARD));
        finishedDeposit("order-101", depositRequest("order-101", "600.00", MethodEnum.CARD));
        Long broken = jdbc.queryForObject("SELECT min(id) FROM webhooks", Long.class);
        jdbc.update("UPDATE webhooks SET notification_url = 'http://[', next_attempt_at = now() - interval '1 minute'"
                + " WHERE id = ?", broken);

        // when
        delivery.deliverDueWebhooks();

        // then
        Map<String, Object> brokenRow = jdbc.queryForMap(
                "SELECT delivered, attempts, last_error FROM webhooks WHERE id = ?", broken);
        assertThat(brokenRow.get("delivered")).isEqualTo(false);
        assertThat(brokenRow.get("attempts")).isEqualTo(1);
        assertThat(brokenRow.get("last_error")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT delivered FROM webhooks WHERE id <> ?", Boolean.class, broken)).isTrue();
        assertThat(FAKE_WEBHOOK_RECEIVER.received()).hasSize(1);
        assertThat(FAKE_WEBHOOK_RECEIVER.received().getFirst().body()).contains("order-101");
    }

    @Test
    @DisplayName("given an address where nobody listens, when the delivery runs, then the I/O error is kept and the row waits for the next try")
    void keepsConnectionError() {
        // given
        finishedDeposit("order-100", depositRequest("order-100", "500.00", MethodEnum.CARD)
                .notificationUrl("http://localhost:1/webhook/transaction"));

        // when
        delivery.deliverDueWebhooks();

        // then
        Map<String, Object> row = jdbc.queryForMap("SELECT delivered, attempts, last_error FROM webhooks");
        assertThat(row.get("delivered")).isEqualTo(false);
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains("I/O error");
    }

    @Test
    @DisplayName("given 6 due webhooks and a merchant failing 5 times, when the delivery runs, then the breaker opens: the 6th is not sent and waits out the lease")
    void stopsSendingWhenBreakerOpens() {
        // given
        for (int i = 0; i < 6; i++) {
            finishedDeposit("order-" + i, depositRequest("order-" + i, "10.00", MethodEnum.CARD));
        }
        FAKE_WEBHOOK_RECEIVER.willAnswer(500, 500, 500, 500, 500);

        // when
        Instant before = Instant.now();
        delivery.deliverDueWebhooks();

        // then
        assertThat(FAKE_WEBHOOK_RECEIVER.received()).hasSize(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM webhooks WHERE attempts = 1", Integer.class)).isEqualTo(5);
        Map<String, Object> waiting = jdbc.queryForMap("SELECT attempts, next_attempt_at FROM webhooks WHERE attempts = 0");
        assertThat(nextAttempt(waiting)).isCloseTo(before.plusSeconds(30), within(2, ChronoUnit.SECONDS));
    }

    @Test
    @DisplayName("given an undelivered webhook created 2 minutes ago, when the gauge refreshes, then the oldest undelivered is about 120 s; after delivery it is 0")
    void reportsOldestUndelivered() {
        // given
        finishedDeposit("order-100", depositRequest("order-100", "500.00", MethodEnum.CARD));
        jdbc.update("UPDATE webhooks SET created_at = now() - interval '120 seconds'");

        // when
        metrics.refreshOldestUndelivered();

        // then
        assertThat(oldestUndelivered()).isBetween(120.0, 125.0);

        // when
        delivery.deliverDueWebhooks();
        metrics.refreshOldestUndelivered();

        // then
        assertThat(oldestUndelivered()).isZero();
    }

    private UUID finishedDeposit(String transactionUid, TransactionRequestDto request) {
        UUID id = asMerchant(shop).post().uri("/api/v1/transactions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request.transactionUid(transactionUid))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody().getUid();
        moveTransactionCreatedAtBack(id, 4);
        simulator.finishDueOperations();
        return id;
    }

    private void makeDue() {
        jdbc.update("UPDATE webhooks SET next_attempt_at = now()");
    }

    private Instant nextAttempt() {
        return nextAttempt(jdbc.queryForMap("SELECT next_attempt_at FROM webhooks"));
    }

    private static Instant nextAttempt(Map<String, Object> row) {
        Object value = row.get("next_attempt_at");
        return value instanceof OffsetDateTime time ? time.toInstant() : ((Timestamp) value).toInstant();
    }

    private double oldestUndelivered() {
        return meterRegistry.get("provider.webhook.undelivered.oldest").gauge().value();
    }
}
