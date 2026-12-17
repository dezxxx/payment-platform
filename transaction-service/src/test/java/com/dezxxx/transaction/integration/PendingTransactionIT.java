package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.transaction.api.model.PendingTransactionDto;
import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.api.model.TransactionStatusDto;
import com.dezxxx.transaction.api.model.TransactionTypeDto;
import com.dezxxx.transaction.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("Recovery of individuals-api → transaction-service: the PENDING transactions to check, the completion of a paid one")
class PendingTransactionIT extends IntegrationTest {

    private static final String CLAIM = "/api/v1/transactions/pending/claim";

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    private static final BigDecimal FUNDS = new BigDecimal("150.00");

    private final List<JdbcTemplate> shards = List.of(shard(SHARD_0), shard(SHARD_1));

    // the other classes leave PENDING transactions in the shared shards
    @BeforeEach
    void nothingIsDue() {
        shards.forEach(shard -> shard.update("UPDATE transactions SET next_check_at = now() + interval '1 day'"));
    }

    @Test
    @DisplayName("given a withdrawal of 100 with a 1.00 fee confirmed over a minute ago, when the due ones are taken, then it comes with its transactionId and 100, the amount to pay out, and is not given again")
    void givesDueWithdrawalOnce() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, FUNDS);
        TransactionConfirmResponseDto confirmed = confirmedWithdrawal(user, wallet, AMOUNT);
        makeDue(confirmed.getTransactionId());

        // when
        List<PendingTransactionDto> claimed = claim();

        // then
        assertThat(claimed).singleElement().satisfies(pending -> {
            assertThat(pending.getUserUid()).isEqualTo(user);
            assertThat(pending.getType()).isEqualTo(TransactionTypeDto.WITHDRAWAL);
            assertThat(pending.getTransaction().getTransactionId()).isEqualTo(confirmed.getTransactionId());
            assertThat(pending.getTransaction().getStatus()).isEqualTo(TransactionStatusDto.PENDING);
            assertThat(pending.getTransaction().getAmount()).isEqualByComparingTo("100.00");
            assertThat(pending.getTransaction().getCurrencyCode()).isEqualTo("USD");
            assertThat(pending.getTransaction().getPaymentMethodId()).isNull();
        });
        assertThat(claim()).isEmpty();
    }

    @Test
    @DisplayName("given a due deposit, when it is taken, then it carries the method and the country of the offer: the payment is created again with the same data")
    void givesDepositWithMethodAndCountry() {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto confirmed = confirmed(user, createWallet(user), AMOUNT);
        makeDue(confirmed.getTransactionId());

        // when
        List<PendingTransactionDto> claimed = claim();

        // then
        assertThat(claimed).singleElement()
                .satisfies(pending -> assertThat(pending.getTransaction()).isEqualTo(confirmed));
    }

    @Test
    @DisplayName("given a transaction cancelled before it is due, when the due ones are taken, then it is not among them")
    void leavesFinishedOut() {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto confirmed = confirmed(user, createWallet(user), AMOUNT);
        cancel(user, confirmed.getTransactionId()).expectStatus().isOk();
        makeDue(confirmed.getTransactionId());

        // when / then
        assertThat(claim()).isEmpty();
    }

    @Test
    @DisplayName("given 10 due transactions on both shards, when two callers take them at once, then each is given to one of them")
    void twoCallersNeverGetTheSame() {
        // given
        List<UUID> due = Stream.generate(UUID::randomUUID).limit(10)
                .map(user -> confirmed(user, createWallet(user), AMOUNT).getTransactionId())
                .toList();
        due.forEach(this::makeDue);

        // when
        CompletableFuture<List<PendingTransactionDto>> first = CompletableFuture.supplyAsync(this::claim);
        CompletableFuture<List<PendingTransactionDto>> second = CompletableFuture.supplyAsync(this::claim);

        // then
        assertThat(Stream.concat(first.join().stream(), second.join().stream())
                .map(pending -> pending.getTransaction().getTransactionId()))
                .containsExactlyInAnyOrderElementsOf(due);
    }

    @Test
    @DisplayName("given a PENDING deposit, when it is completed twice, then COMPLETED both times and the wallet is credited once")
    void completesDepositOnce() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        UUID transactionId = confirmed(user, wallet, AMOUNT).getTransactionId();
        UUID externalId = UUID.randomUUID();

        // when
        TransactionConfirmResponseDto first = ok(complete(user, transactionId, externalId));
        TransactionConfirmResponseDto second = ok(complete(user, transactionId, externalId));

        // then
        assertThat(first.getStatus()).isEqualTo(TransactionStatusDto.COMPLETED);
        assertThat(second.getStatus()).isEqualTo(TransactionStatusDto.COMPLETED);
        assertThat(balance(wallet, user)).isEqualByComparingTo("100.00");
        assertThat(storedExternalId(transactionId, user)).isEqualTo(externalId);
    }

    @Test
    @DisplayName("given a deposit keeping another provider id, when it is completed, then 409 PROVIDER_PAYMENT_MISMATCH, still PENDING and nothing credited")
    void refusesOtherProviderPayment() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        UUID transactionId = confirmed(user, wallet, AMOUNT).getTransactionId();
        providerPayment(user, transactionId, UUID.randomUUID()).expectStatus().isOk();

        // when / then
        complete(user, transactionId, UUID.randomUUID())
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.error").isEqualTo("PROVIDER_PAYMENT_MISMATCH");
        assertThat(storedStatus(transactionId, user)).isEqualTo("PENDING");
        assertThat(balance(wallet, user)).isEqualByComparingTo("0");
    }

    private List<PendingTransactionDto> claim() {
        return client.post().uri(CLAIM).exchange()
                .expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<List<PendingTransactionDto>>() {
                })
                .returnResult()
                .getResponseBody();
    }

    private RestTestClient.ResponseSpec complete(UUID user, UUID transactionId, UUID externalId) {
        return post(user, "/api/v1/transactions/" + transactionId + "/complete",
                Map.of("externalId", externalId.toString()));
    }

    private void makeDue(UUID transactionId) {
        shards.forEach(shard -> shard.update("UPDATE transactions SET next_check_at = now() WHERE uid = ?",
                transactionId));
    }
}
