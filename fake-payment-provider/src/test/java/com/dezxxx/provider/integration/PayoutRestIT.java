package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.PayoutDto;
import com.dezxxx.provider.api.model.PayoutRequestDto;
import com.dezxxx.provider.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("Payouts: /api/v1/payouts")
class PayoutRestIT extends IntegrationTest {

    private MerchantCredentialsDto shop1;

    private MerchantCredentialsDto shop2;

    @BeforeEach
    void registerMerchants() {
        shop1 = register("shop-1");
        shop2 = register("shop-2");
    }

    @Test
    @DisplayName("given a payout, when creating it, then 201 PENDING and the row keeps the amount, the address and the metadata")
    void createsPayout() {
        // given
        PayoutRequestDto request = payoutRequest("payout-100", "1000.00").metadata(Map.of("userId", "user-1"));

        // when
        PayoutDto created = create(shop1, request).expectStatus().isCreated()
                .expectBody(PayoutDto.class).returnResult().getResponseBody();

        // then
        assertThat(created.getStatus().getValue()).isEqualTo("PENDING");
        assertThat(created.getMerchantId()).isEqualTo(shop1.getMerchantId());
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT amount, status, notification_url, metadata ->> 'userId' AS user_id FROM payouts WHERE uid = ?",
                created.getUid());
        assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo("1000.00");
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("notification_url")).isEqualTo(request.getNotificationUrl());
        assertThat(row.get("user_id")).isEqualTo("user-1");
    }

    @Test
    @DisplayName("given a created payout, when the same request comes again, then 200 with the same payout; with another amount, then 400 IDEMPOTENCY_CONFLICT")
    void answersRepeatAndConflict() {
        // given
        UUID id = create(shop1, payoutRequest("payout-100", "1000.00")).expectStatus().isCreated()
                .expectBody(PayoutDto.class).returnResult().getResponseBody().getUid();

        // when, then
        create(shop1, payoutRequest("payout-100", "1000")).expectStatus().isOk()
                .expectBody().jsonPath("$.uid").isEqualTo(id.toString());
        create(shop1, payoutRequest("payout-100", "999.00")).expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(countPayouts()).isEqualTo(1);
    }

    @Test
    @DisplayName("given a payout of 200000 stored while the limit was higher, when the same request comes again under the limit 100000, then 200 with the stored payout; another amount over the limit gives IDEMPOTENCY_CONFLICT")
    void answersRepeatOverCurrentLimit() {
        // given
        UUID id = create(shop1, payoutRequest("payout-100", "90000.00")).expectStatus().isCreated()
                .expectBody(PayoutDto.class).returnResult().getResponseBody().getUid();
        jdbc.update("UPDATE payouts SET amount = 200000.00 WHERE uid = ?", id);

        // when, then
        create(shop1, payoutRequest("payout-100", "200000.00")).expectStatus().isOk()
                .expectBody().jsonPath("$.uid").isEqualTo(id.toString());
        create(shop1, payoutRequest("payout-100", "300000.00")).expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(countPayouts()).isEqualTo(1);
    }

    @Test
    @DisplayName("given the payout limit of the bank transfer 100000, when paying out 100000.00 and 100000.01, then 201 and 400 LIMIT_EXCEEDED")
    void appliesBankTransferLimit() {
        // when, then
        create(shop1, payoutRequest("payout-100", "100000.00")).expectStatus().isCreated();
        create(shop1, payoutRequest("payout-101", "100000.01")).expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("LIMIT_EXCEEDED")
                .jsonPath("$.message").isEqualTo("Transfer limit for BANK_TRANSFER is 100000.00");
        assertThat(countPayouts()).isEqualTo(1);
    }

    @Test
    @DisplayName("given an amount of 0, -5 or 1.001, when creating a payout, then 400 VALIDATION_ERROR naming amount and nothing stored")
    void refusesInvalidAmount() {
        // when, then
        List.of("0.00", "-5.00", "1.001").forEach(amount -> create(shop1, payoutRequest("payout-100", amount))
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").value(message -> assertThat((String) message).startsWith("amount:")));
        assertThat(countPayouts()).isZero();
    }

    @Test
    @DisplayName("given a broken address, when creating a payout, then 400 VALIDATION_ERROR")
    void refusesInvalidAddress() {
        // when, then
        List.of("ftp://merchant/payout", "http://[", "http:///payout").forEach(url ->
                create(shop1, payoutRequest("payout-100", "1.00").notificationUrl(url))
                        .expectStatus().isBadRequest()
                        .expectBody()
                        .jsonPath("$.error").isEqualTo("VALIDATION_ERROR"));
        assertThat(countPayouts()).isZero();
    }

    @Test
    @DisplayName("given a payout of shop-1, when shop-1 and shop-2 get it, then 200 and 404")
    void showsPayoutOnlyToItsMerchant() {
        // given
        UUID id = create(shop1, payoutRequest("payout-100", "1000.00")).expectStatus().isCreated()
                .expectBody(PayoutDto.class).returnResult().getResponseBody().getUid();

        // when, then
        asMerchant(shop1).get().uri("/api/v1/payouts/{id}", id).exchange().expectStatus().isOk();
        asMerchant(shop2).get().uri("/api/v1/payouts/{id}", id)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.message").isEqualTo("Payout not found");
    }

    @Test
    @DisplayName("given payouts of two merchants on two days, when shop-1 lists without dates and for one day, then only its own, newest first")
    void listsOwnPayouts() {
        // given
        UUID older = createWithCreatedAt(shop1, "payout-100", "2026-11-01T10:00:00Z");
        UUID newer = createWithCreatedAt(shop1, "payout-101", "2026-11-02T10:00:00Z");
        createWithCreatedAt(shop2, "payout-200", "2026-11-02T10:00:00Z");

        // when, then
        assertThat(listPayouts("/api/v1/payouts")).extracting(PayoutDto::getUid).containsExactly(newer, older);
        assertThat(listPayouts("/api/v1/payouts?start_date=2026-11-02T00:00:00Z&end_date=2026-11-02T23:59:59Z"))
                .extracting(PayoutDto::getUid).containsExactly(newer);
    }

    private RestTestClient.ResponseSpec create(MerchantCredentialsDto merchant, PayoutRequestDto request) {
        return asMerchant(merchant).post().uri("/api/v1/payouts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .exchange();
    }

    private UUID createWithCreatedAt(MerchantCredentialsDto merchant, String transactionUid, String createdAt) {
        UUID id = create(merchant, payoutRequest(transactionUid, "10.00")).expectStatus().isCreated()
                .expectBody(PayoutDto.class).returnResult().getResponseBody().getUid();
        jdbc.update("UPDATE payouts SET created_at = ? WHERE uid = ?", OffsetDateTime.parse(createdAt), id);
        return id;
    }

    private List<PayoutDto> listPayouts(String uri) {
        return asMerchant(shop1).get().uri(uri)
                .exchange()
                .expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<List<PayoutDto>>() {
                })
                .returnResult()
                .getResponseBody();
    }

    private int countPayouts() {
        return jdbc.queryForObject("SELECT count(*) FROM payouts", Integer.class);
    }
}
