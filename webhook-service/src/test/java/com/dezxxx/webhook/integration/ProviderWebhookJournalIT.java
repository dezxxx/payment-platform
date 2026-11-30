package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@DisplayName("bank → provider_webhooks: every webhook is a row, rejected ones too, with the answer it got")
class ProviderWebhookJournalIT extends IntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("given a signed SUCCESS, when the bank sends it, then the row keeps the body, our ids, the outcome and the answer 200")
    void acceptedWebhookIsRecorded() {
        // given
        UUID transactionId = UUID.randomUUID();
        UUID providerOperationId = UUID.randomUUID();
        String body = "{\"id\":\"" + providerOperationId + "\",\"status\":\"SUCCESS\",\"externalId\":\""
                + transactionId + "\",\"metadata\":{\"userId\":\"" + UUID.randomUUID() + "\"}}";
        String signature = bankSignature(body);

        // when
        sendWebhook("/webhook/transaction", body, signature).expectStatus().isOk();

        // then
        assertThat(answeredRow(signature))
                .containsEntry("path", "/webhook/transaction")
                .containsEntry("body", body)
                .containsEntry("signature_valid", true)
                .containsEntry("transaction_id", transactionId)
                .containsEntry("provider_operation_id", providerOperationId)
                .containsEntry("outcome", "SUCCESS")
                .containsEntry("response_status", 200)
                .containsEntry("error", null);
    }

    @Test
    @DisplayName("given a wrong signature, when it is sent, then the row keeps the body, signature_valid false and the answer 401 with its reason")
    void wrongSignatureIsRecorded() {
        // given
        String body = statusUpdate("SUCCESS", UUID.randomUUID(), UUID.randomUUID());
        String signature = randomSignature();

        // when
        sendWebhook("/webhook/payout", body, signature).expectStatus().isUnauthorized();

        // then
        assertThat(answeredRow(signature))
                .containsEntry("body", body)
                .containsEntry("signature_valid", false)
                .containsEntry("transaction_id", null)
                .containsEntry("response_status", 401)
                .containsEntry("error", "Wrong signature");
    }

    @Test
    @DisplayName("given a signed webhook whose externalId is not ours, when it is sent, then the row keeps no ids and the answer 400 naming externalId")
    void foreignIdsAreRecorded() {
        // given
        String body = "{\"id\":\"" + UUID.randomUUID() + "\",\"status\":\"SUCCESS\",\"externalId\":\"order-42\","
                + "\"metadata\":{\"userId\":\"" + UUID.randomUUID() + "\"}}";
        String signature = bankSignature(body);

        // when
        sendWebhook("/webhook/transaction", body, signature).expectStatus().isBadRequest();

        // then
        Map<String, Object> row = answeredRow(signature);
        assertThat(row).containsEntry("signature_valid", true)
                .containsEntry("transaction_id", null)
                .containsEntry("response_status", 400);
        assertThat(row.get("error")).asString().startsWith("externalId");
    }

    @Test
    @DisplayName("given a body over 64 KB, when it is sent, then the row has no body and the answer 400")
    void tooLargeBodyIsRecordedWithoutIt() {
        // given
        String signature = randomSignature();

        // when
        sendWebhook("/webhook/transaction", "x".repeat(70_000), signature).expectStatus().isBadRequest();

        // then
        assertThat(answeredRow(signature))
                .containsEntry("body", null)
                .containsEntry("signature_valid", false)
                .containsEntry("response_status", 400);
    }

    @Test
    @DisplayName("given the bank sends the same webhook twice, when both are taken, then there are two rows with the same transaction_id, both answered 200")
    void repeatedWebhookIsTwoRows() {
        // given
        UUID transactionId = UUID.randomUUID();
        String body = statusUpdate("FAILED", transactionId, UUID.randomUUID());
        String signature = bankSignature(body);

        // when
        sendWebhook("/webhook/payout", body, signature).expectStatus().isOk();
        sendWebhook("/webhook/payout", body, signature).expectStatus().isOk();

        // then
        await().atMost(KAFKA_WAIT).until(() -> jdbcTemplate.queryForObject("""
                SELECT count(*) FROM provider_webhooks
                WHERE transaction_id = ? AND response_status = 200 AND outcome = 'FAILED'
                """, Integer.class, transactionId) == 2);
    }

    // the answer is written after the response has gone, so the row is read once it has one
    private Map<String, Object> answeredRow(String signature) {
        return await().atMost(KAFKA_WAIT).until(() -> {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                    SELECT path, body, signature_valid, transaction_id, provider_operation_id, outcome,
                           response_status, error, answered_at
                    FROM provider_webhooks
                    WHERE signature = ?
                    ORDER BY id DESC
                    """, signature);
            return rows.isEmpty() ? null : rows.getFirst();
        }, row -> row != null && row.get("answered_at") != null);
    }

    private static String randomSignature() {
        byte[] bytes = new byte[32];
        ThreadLocalRandom.current().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
