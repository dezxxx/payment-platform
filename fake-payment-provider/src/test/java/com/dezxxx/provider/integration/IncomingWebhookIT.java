package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.PayoutDto;
import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.TransactionRequestDto.MethodEnum;
import com.dezxxx.provider.crypto.WebhookSigner;
import com.dezxxx.provider.integration.support.IntegrationTest;
import com.dezxxx.provider.simulator.SimulatorScheduler;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("Incoming outcome from the payment network: /webhook/transaction, /webhook/payout")
class IncomingWebhookIT extends IntegrationTest {

    @Autowired
    private WebhookSigner webhookSigner;

    @Autowired
    private SimulatorScheduler simulator;

    private MerchantCredentialsDto shop;

    @BeforeEach
    void registerMerchant() {
        shop = register("shop-1");
    }

    @Test
    @DisplayName("given a PENDING deposit, when a signed FAILED arrives, then 200, FAILED, the INBOUND row is kept and an OUTBOUND webhook carries the reason")
    void failsPendingDeposit() {
        // given
        UUID id = createDeposit("order-100");

        // when
        postSigned("/webhook/transaction", statusUpdate(id, "FAILED", "Card declined"))
                .expectStatus().isOk();

        // then
        assertThat(transactionStatus(id)).isEqualTo("FAILED");
        assertThat(countWebhooks("INBOUND", "TRANSACTION")).isEqualTo(1);
        Map<String, Object> outbound = jdbc.queryForMap("SELECT payload ->> 'status' AS status,"
                + " payload ->> 'reason' AS reason, notification_url FROM webhooks WHERE direction = 'OUTBOUND'");
        assertThat(outbound.get("status")).isEqualTo("FAILED");
        assertThat(outbound.get("reason")).isEqualTo("Card declined");
        assertThat(outbound.get("notification_url")).isEqualTo(FAKE_WEBHOOK_RECEIVER.url("/webhook/transaction"));
    }

    @Test
    @DisplayName("given a deposit the simulator already finished with SUCCESS, when a late FAILED arrives, then 200, it stays SUCCESS, the INBOUND row is kept, no second OUTBOUND")
    void keepsFirstOutcome() {
        // given
        UUID id = createDeposit("order-100");
        moveTransactionCreatedAtBack(id, 4);
        simulator.finishDueOperations();

        // when
        postSigned("/webhook/transaction", statusUpdate(id, "FAILED", "late")).expectStatus().isOk();

        // then
        assertThat(transactionStatus(id)).isEqualTo("SUCCESS");
        assertThat(countWebhooks("INBOUND", "TRANSACTION")).isEqualTo(1);
        assertThat(countWebhooks("OUTBOUND", "TRANSACTION")).isEqualTo(1);
    }

    @Test
    @DisplayName("given the network resends the same FAILED, when both arrive, then 200 twice, two INBOUND rows for audit and one OUTBOUND")
    void sendsOneOutboundForRepeatedOutcome() {
        // given
        UUID id = createDeposit("order-100");
        String body = statusUpdate(id, "FAILED", "Card declined");

        // when
        postSigned("/webhook/transaction", body).expectStatus().isOk();
        postSigned("/webhook/transaction", body).expectStatus().isOk();

        // then
        assertThat(transactionStatus(id)).isEqualTo("FAILED");
        assertThat(countWebhooks("INBOUND", "TRANSACTION")).isEqualTo(2);
        assertThat(countWebhooks("OUTBOUND", "TRANSACTION")).isEqualTo(1);
    }

    @Test
    @DisplayName("given a PENDING payout, when a signed SUCCESS arrives, then 200 and SUCCESS with an OUTBOUND PAYOUT webhook")
    void finishesPendingPayout() {
        // given
        UUID id = asMerchant(shop).post().uri("/api/v1/payouts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(payoutRequest("payout-100", "1000.00"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(PayoutDto.class).returnResult().getResponseBody().getUid();

        // when
        postSigned("/webhook/payout", statusUpdate(id, "SUCCESS", null)).expectStatus().isOk();

        // then
        assertThat(payoutStatus(id)).isEqualTo("SUCCESS");
        assertThat(countWebhooks("INBOUND", "PAYOUT")).isEqualTo(1);
        assertThat(countWebhooks("OUTBOUND", "PAYOUT")).isEqualTo(1);
    }

    @Test
    @DisplayName("given an unknown operation id, when a signed outcome arrives, then 404 and nothing stored")
    void answersUnknownOperation() {
        // when, then
        postSigned("/webhook/transaction", statusUpdate(UUID.randomUUID(), "FAILED", null))
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("NOT_FOUND");
        assertThat(countWebhooks("INBOUND", "TRANSACTION")).isZero();
    }

    @Test
    @DisplayName("given a body signed with another secret, when it arrives, then 401 Wrong signature and the deposit stays PENDING")
    void refusesWrongSignature() {
        // given
        UUID id = createDeposit("order-100");
        String body = statusUpdate(id, "FAILED", null);

        // when, then
        postWithSignature("/webhook/transaction", body, webhookSigner.sign("another-secret", bytes(body)))
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.error").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.message").isEqualTo("Wrong signature");
        assertThat(transactionStatus(id)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("given a body changed after signing, when it arrives, then 401: the signature covers every byte")
    void refusesChangedBody() {
        // given
        UUID id = createDeposit("order-100");
        String signature = webhookSigner.sign(NETWORK_SECRET, bytes(statusUpdate(id, "SUCCESS", null)));

        // when, then
        postWithSignature("/webhook/transaction", statusUpdate(id, "FAILED", null), signature)
                .expectStatus().isUnauthorized();
        assertThat(transactionStatus(id)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("given no X-Signature header, when an outcome arrives, then 401")
    void refusesMissingSignature() {
        // given
        UUID id = createDeposit("order-100");

        // when, then
        client.post().uri("/webhook/transaction")
                .contentType(MediaType.APPLICATION_JSON)
                .body(statusUpdate(id, "FAILED", null))
                .exchange()
                .expectStatus().isUnauthorized();
        assertThat(transactionStatus(id)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("given a body over 64 KB, when it arrives, then 400 VALIDATION_ERROR before the signature is checked")
    void refusesBodyOverLimit() {
        // given
        String body = "{\"reason\":\"" + "a".repeat(64 * 1024) + "\"}";

        // when, then
        postWithSignature("/webhook/transaction", body, webhookSigner.sign(NETWORK_SECRET, bytes(body)))
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").isEqualTo("Body is larger than 65536B");
    }

    @Test
    @DisplayName("given a signed body without status or with a broken one, when it arrives, then 400 VALIDATION_ERROR")
    void refusesSignedInvalidBody() {
        // given
        UUID id = createDeposit("order-100");

        // when, then
        postSigned("/webhook/transaction", "{\"uid\":\"" + id + "\"}")
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR");
        postSigned("/webhook/transaction", "{\"uid\":\"" + id + "\",\"status\":\"PENDING\"}")
                .expectStatus().isBadRequest();
        assertThat(transactionStatus(id)).isEqualTo("PENDING");
    }

    private UUID createDeposit(String transactionUid) {
        return asMerchant(shop).post().uri("/api/v1/transactions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(depositRequest(transactionUid, "500.00", MethodEnum.CARD))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody().getUid();
    }

    private RestTestClient.ResponseSpec postSigned(String path, String body) {
        return postWithSignature(path, body, webhookSigner.sign(NETWORK_SECRET, bytes(body)));
    }

    private RestTestClient.ResponseSpec postWithSignature(String path, String body, String signature) {
        return client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Signature", signature)
                .body(bytes(body))
                .exchange();
    }

    private static String statusUpdate(UUID id, String status, String reason) {
        return reason == null
                ? "{\"uid\":\"" + id + "\",\"status\":\"" + status + "\"}"
                : "{\"uid\":\"" + id + "\",\"status\":\"" + status + "\",\"reason\":\"" + reason + "\"}";
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }
}
