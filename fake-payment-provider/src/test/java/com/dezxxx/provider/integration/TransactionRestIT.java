package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.TransactionRequestDto;
import com.dezxxx.provider.api.model.TransactionRequestDto.MethodEnum;
import com.dezxxx.provider.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("Deposits: /api/v1/transactions")
class TransactionRestIT extends IntegrationTest {

    private MerchantCredentialsDto shop1;

    private MerchantCredentialsDto shop2;

    @BeforeEach
    void registerMerchants() {
        shop1 = register("shop-1");
        shop2 = register("shop-2");
    }

    @Test
    @DisplayName("given a deposit by card, when creating it, then 201 PENDING with the gateway id, and the row keeps every field and the metadata")
    void createsDeposit() {
        // given
        TransactionRequestDto request = depositRequest("order-100", "500.00", MethodEnum.CARD)
                .description("Top up")
                .metadata(Map.of("userId", "user-1"));

        // when
        TransactionDto created = create(shop1, request).expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody();

        // then
        assertThat(created.getStatus().getValue()).isEqualTo("PENDING");
        assertThat(created.getMerchantId()).isEqualTo(shop1.getMerchantId());
        assertThat(created.getAmount()).isEqualByComparingTo("500.00");
        assertThat(created.getTransactionUid()).isEqualTo("order-100");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT transaction_uid, amount, currency, method, status, description, notification_url,"
                        + " metadata ->> 'userId' AS user_id FROM transactions WHERE uid = ?", created.getUid());
        assertThat(row.get("transaction_uid")).isEqualTo("order-100");
        assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo("500.00");
        assertThat(row.get("currency")).isEqualTo("USD");
        assertThat(row.get("method")).isEqualTo("CARD");
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("description")).isEqualTo("Top up");
        assertThat(row.get("notification_url")).isEqualTo(request.getNotificationUrl());
        assertThat(row.get("user_id")).isEqualTo("user-1");
    }

    @Test
    @DisplayName("given a deposit without metadata, when creating it and repeating it, then 201 with an empty JSON object stored, and 200 on the repeat")
    void createsDepositWithoutMetadata() {
        // when
        TransactionDto created = create(shop1, depositRequest("order-100", "10.00", MethodEnum.CARD))
                .expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody();

        // then
        String metadata = jdbc.queryForObject("SELECT metadata::text FROM transactions WHERE uid = ?",
                String.class, created.getUid());
        assertThat(metadata).isEqualTo("{}");
        create(shop1, depositRequest("order-100", "10.00", MethodEnum.CARD)).expectStatus().isOk();
    }

    @Test
    @DisplayName("given a created deposit, when the same request comes again, then 200 with the same operation and still one row")
    void answersRepeatWithStoredDeposit() {
        // given
        TransactionRequestDto request = depositRequest("order-100", "500.00", MethodEnum.CARD).metadata(Map.of("userId", "u"));
        UUID id = create(shop1, request).expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody().getUid();

        // when
        TransactionDto repeated = create(shop1, request).expectStatus().isOk()
                .expectBody(TransactionDto.class).returnResult().getResponseBody();

        // then
        assertThat(repeated.getUid()).isEqualTo(id);
        assertThat(countTransactions()).isEqualTo(1);
    }

    @Test
    @DisplayName("given a deposit of 500.00, when a repeat says 500, then 200: the same amount written differently")
    void treatsSameAmountWithOtherScaleAsRepeat() {
        // given
        create(shop1, depositRequest("order-100", "500.00", MethodEnum.CARD)).expectStatus().isCreated();

        // when, then
        create(shop1, depositRequest("order-100", "500", MethodEnum.CARD)).expectStatus().isOk();
        assertThat(countTransactions()).isEqualTo(1);
    }

    @Test
    @DisplayName("given a created deposit, when the same transactionUid comes with another amount, method, description or metadata, then 400 IDEMPOTENCY_CONFLICT and the row is unchanged")
    void refusesSameTransactionUidWithOtherTerms() {
        // given
        create(shop1, depositRequest("order-100", "500.00", MethodEnum.CARD).description("a").metadata(Map.of("k", "v")))
                .expectStatus().isCreated();

        // when, then
        List.of(depositRequest("order-100", "999.00", MethodEnum.CARD).description("a").metadata(Map.of("k", "v")),
                depositRequest("order-100", "500.00", MethodEnum.BANK_TRANSFER).description("a").metadata(Map.of("k", "v")),
                depositRequest("order-100", "500.00", MethodEnum.CARD).description("b").metadata(Map.of("k", "v")),
                depositRequest("order-100", "500.00", MethodEnum.CARD).description("a").metadata(Map.of("k", "other")),
                depositRequest("order-100", "500.00", MethodEnum.CARD).description("a").metadata(Map.of("k", "v"))
                        .currency("EUR"))
                .forEach(conflict -> create(shop1, conflict)
                        .expectStatus().isBadRequest()
                        .expectBody()
                        .jsonPath("$.error").isEqualTo("IDEMPOTENCY_CONFLICT")
                        .jsonPath("$.message").isEqualTo("transactionUid order-100 is already used with other data"));
        BigDecimal stored = jdbc.queryForObject("SELECT amount FROM transactions", BigDecimal.class);
        assertThat(stored).isEqualByComparingTo("500.00");
        assertThat(countTransactions()).isEqualTo(1);
    }

    @Test
    @DisplayName("given a deposit of 20000 stored while the card limit was higher, when the same request comes again under the limit 10000, then 200 with the stored deposit: the limit applies to a new operation only")
    void answersRepeatOverCurrentLimit() {
        // given
        TransactionRequestDto request = depositRequest("order-100", "9000.00", MethodEnum.CARD);
        UUID id = create(shop1, request).expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody().getUid();
        jdbc.update("UPDATE transactions SET amount = 20000.00 WHERE uid = ?", id);

        // when
        TransactionDto repeated = create(shop1, depositRequest("order-100", "20000.00", MethodEnum.CARD))
                .expectStatus().isOk()
                .expectBody(TransactionDto.class).returnResult().getResponseBody();

        // then
        assertThat(repeated.getUid()).isEqualTo(id);
        assertThat(repeated.getAmount()).isEqualByComparingTo("20000.00");
        assertThat(countTransactions()).isEqualTo(1);
    }

    @Test
    @DisplayName("given a stored deposit, when its transactionUid comes with another amount over the limit, then 400 IDEMPOTENCY_CONFLICT, not LIMIT_EXCEEDED: the number is taken")
    void reportsConflictBeforeLimit() {
        // given
        create(shop1, depositRequest("order-100", "500.00", MethodEnum.CARD)).expectStatus().isCreated();

        // when, then
        create(shop1, depositRequest("order-100", "20000.00", MethodEnum.CARD)).expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(countTransactions()).isEqualTo(1);
    }

    @Test
    @DisplayName("given 8 identical requests sent at the same moment, when they all arrive, then one 201, seven 200 and one row: the unique key holds where a check in code would let both through")
    void acceptsParallelRepeatsOnce() throws Exception {
        // given
        TransactionRequestDto request = depositRequest("order-100", "500.00", MethodEnum.CARD);
        int requests = 8;
        CountDownLatch start = new CountDownLatch(1);

        // when
        List<Integer> statuses;
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            List<Future<Integer>> answers = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                answers.add(pool.submit(() -> {
                    start.await();
                    return create(shop1, request).returnResult(String.class).getStatus().value();
                }));
            }
            start.countDown();
            statuses = new ArrayList<>();
            for (Future<Integer> answer : answers) {
                statuses.add(answer.get(30, TimeUnit.SECONDS));
            }
        }

        // then
        assertThat(statuses).containsOnly(201, 200);
        assertThat(statuses).filteredOn(status -> status == 201).hasSize(1);
        assertThat(countTransactions()).isEqualTo(1);
    }

    @Test
    @DisplayName("given shop-1 has order-100, when shop-2 sends its own order-100, then 201: transactionUid is unique per merchant")
    void acceptsSameTransactionUidOfAnotherMerchant() {
        // given
        create(shop1, depositRequest("order-100", "500.00", MethodEnum.CARD)).expectStatus().isCreated();

        // when, then
        create(shop2, depositRequest("order-100", "75.00", MethodEnum.CARD)).expectStatus().isCreated();
        assertThat(countTransactions()).isEqualTo(2);
    }

    @Test
    @DisplayName("given a notificationUrl that does not parse or has no host, when creating a deposit, then 400 VALIDATION_ERROR naming it and nothing stored")
    void refusesNotificationUrlWithoutHost() {
        // when, then
        List.of("http://[", "http:///webhook/transaction").forEach(url ->
                create(shop1, depositRequest("order-100", "10.00", MethodEnum.CARD).notificationUrl(url))
                        .expectStatus().isBadRequest()
                        .expectBody()
                        .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                        .jsonPath("$.message").isEqualTo("notificationUrl is not a valid URL: " + url));
        assertThat(countTransactions()).isZero();
    }

    @Test
    @DisplayName("given the card limit 10000, when depositing exactly 10000.00, then 201")
    void acceptsCardAmountAtLimit() {
        // when, then
        create(shop1, depositRequest("order-100", "10000.00", MethodEnum.CARD)).expectStatus().isCreated();
    }

    @Test
    @DisplayName("given the card limit 10000, when depositing 10000.01, then 400 LIMIT_EXCEEDED with the limit and nothing stored")
    void refusesCardAmountOverLimit() {
        // when, then
        create(shop1, depositRequest("order-100", "10000.01", MethodEnum.CARD))
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("LIMIT_EXCEEDED")
                .jsonPath("$.message").isEqualTo("Transfer limit for CARD is 10000.00");
        assertThat(countTransactions()).isZero();
    }

    @Test
    @DisplayName("given the bank transfer limit 100000, when depositing 100000.00 and 100000.01, then 201 and 400 LIMIT_EXCEEDED")
    void appliesBankTransferLimit() {
        // when, then
        create(shop1, depositRequest("order-100", "100000.00", MethodEnum.BANK_TRANSFER)).expectStatus().isCreated();
        create(shop1, depositRequest("order-101", "100000.01", MethodEnum.BANK_TRANSFER))
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.message").isEqualTo("Transfer limit for BANK_TRANSFER is 100000.00");
        assertThat(countTransactions()).isEqualTo(1);
    }

    @Test
    @DisplayName("given broken fields, when creating a deposit, then 400 VALIDATION_ERROR naming the field and nothing stored")
    void refusesInvalidFields() {
        // given
        Map<String, TransactionRequestDto> invalid = Map.of(
                "amount:", depositRequest("order-100", "0.00", MethodEnum.CARD),
                "amount: numeric value out of bounds", depositRequest("order-101", "1.001", MethodEnum.CARD),
                "currency:", depositRequest("order-102", "1.00", MethodEnum.CARD).currency("usd"),
                "notificationUrl:", depositRequest("order-103", "1.00", MethodEnum.CARD).notificationUrl("not-a-url"),
                "notificationUrl: size", depositRequest("order-104", "1.00", MethodEnum.CARD)
                        .notificationUrl("http://merchant/" + "a".repeat(2040)),
                "transactionUid:", depositRequest("", "1.00", MethodEnum.CARD),
                "metadata:", depositRequest("order-106", "1.00", MethodEnum.CARD).metadata(metadataWithKeys(21)));

        // when, then
        invalid.forEach((field, request) -> create(shop1, request)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").value(message -> assertThat((String) message).startsWith(field)));
        assertThat(countTransactions()).isZero();
    }

    @Test
    @DisplayName("given a body that is not JSON or has an unknown method, when creating a deposit, then 400 VALIDATION_ERROR")
    void refusesUnreadableBody() {
        // when, then
        List.of("{not json", "{\"transactionUid\":\"o\",\"amount\":1,\"currency\":\"USD\",\"method\":\"CASH\","
                        + "\"notificationUrl\":\"http://m/w\"}")
                .forEach(body -> asMerchant(shop1).post().uri("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .exchange()
                        .expectStatus().isBadRequest()
                        .expectBody()
                        .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                        .jsonPath("$.message").isEqualTo("Request body is not valid JSON"));
    }

    @Test
    @DisplayName("given no credentials, when creating a deposit, then 401 and nothing stored")
    void refusesAnonymousDeposit() {
        // when, then
        client.post().uri("/api/v1/transactions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(depositRequest("order-100", "1.00", MethodEnum.CARD))
                .exchange()
                .expectStatus().isUnauthorized();
        assertThat(countTransactions()).isZero();
    }

    @Test
    @DisplayName("given a deposit of shop-1, when shop-1 gets it, then 200; when shop-2 gets it, then 404: a stranger's operation is not shown")
    void showsDepositOnlyToItsMerchant() {
        // given
        UUID id = create(shop1, depositRequest("order-100", "500.00", MethodEnum.CARD)).expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody().getUid();

        // when, then
        asMerchant(shop1).get().uri("/api/v1/transactions/{id}", id)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.uid").isEqualTo(id.toString())
                .jsonPath("$.transactionUid").isEqualTo("order-100");
        asMerchant(shop2).get().uri("/api/v1/transactions/{id}", id)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("NOT_FOUND")
                .jsonPath("$.message").isEqualTo("Transaction not found");
    }

    @Test
    @DisplayName("given an unknown or a broken id, when getting a deposit, then 404 and 400")
    void answersUnknownAndBrokenId() {
        // when, then
        asMerchant(shop1).get().uri("/api/v1/transactions/{id}", UUID.randomUUID())
                .exchange()
                .expectStatus().isNotFound();
        asMerchant(shop1).get().uri("/api/v1/transactions/not-a-uuid")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR");
    }

    @Test
    @DisplayName("given deposits of two merchants, when shop-1 lists without dates, then only its own, newest first")
    void listsOwnDepositsNewestFirst() {
        // given
        UUID older = createWithCreatedAt(shop1, "order-100", "2026-11-01T10:00:00Z");
        UUID newer = createWithCreatedAt(shop1, "order-101", "2026-11-02T10:00:00Z");
        createWithCreatedAt(shop2, "order-200", "2026-11-03T10:00:00Z");

        // when
        List<TransactionDto> page = listTransactions(asMerchant(shop1), "/api/v1/transactions");

        // then
        assertThat(page).extracting(TransactionDto::getUid).containsExactly(newer, older);
    }

    @Test
    @DisplayName("given deposits on 1, 2 and 3 November, when listing from the 2nd to the 3rd at 10:00, then both bounds are included")
    void listsDepositsOfPeriodWithBothBoundsIncluded() {
        // given
        createWithCreatedAt(shop1, "order-100", "2026-11-01T10:00:00Z");
        UUID second = createWithCreatedAt(shop1, "order-101", "2026-11-02T10:00:00Z");
        UUID third = createWithCreatedAt(shop1, "order-102", "2026-11-03T10:00:00Z");

        // when
        List<TransactionDto> page = listTransactions(asMerchant(shop1),
                "/api/v1/transactions?start_date=2026-11-02T10:00:00Z&end_date=2026-11-03T10:00:00Z");

        // then
        assertThat(page).extracting(TransactionDto::getUid).containsExactly(third, second);
    }

    @Test
    @DisplayName("given only start_date or only end_date, when listing, then the other bound is open")
    void listsDepositsWithOneBound() {
        // given
        UUID first = createWithCreatedAt(shop1, "order-100", "2026-11-01T10:00:00Z");
        UUID second = createWithCreatedAt(shop1, "order-101", "2026-11-02T10:00:00Z");

        // when, then
        assertThat(listTransactions(asMerchant(shop1), "/api/v1/transactions?start_date=2026-11-02T00:00:00Z"))
                .extracting(TransactionDto::getUid).containsExactly(second);
        assertThat(listTransactions(asMerchant(shop1), "/api/v1/transactions?end_date=2026-11-02T00:00:00Z"))
                .extracting(TransactionDto::getUid).containsExactly(first);
    }

    @Test
    @DisplayName("given three deposits, when listing pages of 2, then page 0 has the two newest and page 1 the oldest")
    void pagesDeposits() {
        // given
        UUID first = createWithCreatedAt(shop1, "order-100", "2026-11-01T10:00:00Z");
        UUID second = createWithCreatedAt(shop1, "order-101", "2026-11-02T10:00:00Z");
        UUID third = createWithCreatedAt(shop1, "order-102", "2026-11-03T10:00:00Z");

        // when, then
        assertThat(listTransactions(asMerchant(shop1), "/api/v1/transactions?page=0&size=2"))
                .extracting(TransactionDto::getUid).containsExactly(third, second);
        assertThat(listTransactions(asMerchant(shop1), "/api/v1/transactions?page=1&size=2"))
                .extracting(TransactionDto::getUid).containsExactly(first);
    }

    @Test
    @DisplayName("given a page size over 100, a negative page or a broken date, when listing, then 400 VALIDATION_ERROR")
    void refusesInvalidListParameters() {
        // when, then
        List.of("/api/v1/transactions?size=101", "/api/v1/transactions?page=-1",
                        "/api/v1/transactions?start_date=yesterday")
                .forEach(uri -> asMerchant(shop1).get().uri(uri)
                        .exchange()
                        .expectStatus().isBadRequest()
                        .expectBody()
                        .jsonPath("$.error").isEqualTo("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("given a merchant, when sending DELETE to the deposits, then 405 METHOD_NOT_ALLOWED")
    void refusesUnsupportedMethod() {
        // when, then
        asMerchant(shop1).delete().uri("/api/v1/transactions")
                .exchange()
                .expectStatus().isEqualTo(405)
                .expectBody()
                .jsonPath("$.error").isEqualTo("METHOD_NOT_ALLOWED");
    }

    private RestTestClient.ResponseSpec create(MerchantCredentialsDto merchant, TransactionRequestDto request) {
        return asMerchant(merchant).post().uri("/api/v1/transactions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .exchange();
    }

    private UUID createWithCreatedAt(MerchantCredentialsDto merchant, String transactionUid, String createdAt) {
        UUID id = create(merchant, depositRequest(transactionUid, "10.00", MethodEnum.CARD)).expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody().getUid();
        jdbc.update("UPDATE transactions SET created_at = ? WHERE uid = ?", OffsetDateTime.parse(createdAt), id);
        return id;
    }

    private List<TransactionDto> listTransactions(RestTestClient merchant, String uri) {
        return merchant.get().uri(uri)
                .exchange()
                .expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<List<TransactionDto>>() {
                })
                .returnResult()
                .getResponseBody();
    }

    private int countTransactions() {
        return jdbc.queryForObject("SELECT count(*) FROM transactions", Integer.class);
    }

    private static Map<String, String> metadataWithKeys(int count) {
        Map<String, String> metadata = new HashMap<>();
        for (int i = 0; i < count; i++) {
            metadata.put("key" + i, "value");
        }
        return metadata;
    }
}
