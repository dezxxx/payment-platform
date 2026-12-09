package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.transaction.api.model.DepositInitRequestDto;
import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.api.model.TransactionInitResponseDto;
import com.dezxxx.transaction.api.model.TransactionStatusDto;
import com.dezxxx.transaction.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

@DisplayName("TransactionRestControllerV1: deposit against two real shards")
class TransactionRestControllerV1IT extends IntegrationTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    @Test
    @DisplayName("given the user's wallet, when init, then 200 with amount, fee 0, total, the wallet currency, an"
            + " offerToken valid for 5 minutes, nothing written")
    void initsDeposit() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        Instant before = Instant.now();

        // when
        TransactionInitResponseDto offer = post(user, "/api/v1/transactions/deposit/init",
                new DepositInitRequestDto().walletUid(wallet).amount(AMOUNT).paymentMethodId(CARD).country("UKR"))
                .expectStatus().isOk()
                .expectBody(TransactionInitResponseDto.class)
                .returnResult()
                .getResponseBody();

        // then
        assertThat(offer.getAmount()).isEqualByComparingTo("100.00");
        assertThat(offer.getFee()).isEqualByComparingTo("0");
        assertThat(offer.getTotal()).isEqualByComparingTo("100.00");
        assertThat(offer.getCurrencyCode()).isEqualTo("USD");
        assertThat(offer.getOfferToken()).contains(".");
        assertThat(offer.getExpiresAt().toInstant())
                .isBetween(before.plus(Duration.ofMinutes(5)), Instant.now().plus(Duration.ofMinutes(5)));
        assertThat(transactions(user)).isZero();
    }

    @Test
    @DisplayName("given another user's wallet, when init, then 404 WALLET_NOT_FOUND")
    void initRefusesForeignWallet() {
        // given
        UUID wallet = createWallet(UUID.randomUUID());

        // when / then
        post(UUID.randomUUID(), "/api/v1/transactions/deposit/init",
                new DepositInitRequestDto().walletUid(wallet).amount(AMOUNT).paymentMethodId(CARD).country("UKR"))
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("WALLET_NOT_FOUND");
    }

    @Test
    @DisplayName("given an amount with 3 decimals, when init, then 400 VALIDATION_ERROR naming the field")
    void initRefusesThreeDecimals() {
        // when / then
        post(UUID.randomUUID(), "/api/v1/transactions/deposit/init",
                new DepositInitRequestDto().walletUid(UUID.randomUUID()).amount(new BigDecimal("1.234"))
                        .paymentMethodId(CARD).country("UKR"))
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.details[0]").value(detail -> assertThat((String) detail).startsWith("amount:"));
    }

    @Test
    @DisplayName("given an empty offerToken, when confirm, then 400 VALIDATION_ERROR and nothing written")
    void confirmRefusesEmptyToken() {
        // given
        UUID user = UUID.randomUUID();

        // when / then
        confirmDeposit(user, "")
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.details[0]").value(detail -> assertThat((String) detail).startsWith("offerToken:"));
        assertThat(transactions(user)).isZero();
    }

    @Test
    @DisplayName("given the offer, when confirm, then 200 PENDING with a payment key, the transaction with the method and the key in one shard")
    void confirmsDeposit() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);

        // when
        TransactionConfirmResponseDto confirmed = confirmed(user, wallet, AMOUNT);

        // then
        assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.PENDING);
        Map<String, Object> transaction = jdbc.queryForMap(
                "SELECT type::text AS type, status, wallet_uid, amount, fee, request_id, payment_method_id, payment_key"
                        + " FROM transactions"
                        + " WHERE uid = ? AND user_uid = ?", confirmed.getTransactionId(), user);
        assertThat(transaction).containsEntry("type", "DEPOSIT").containsEntry("status", "PENDING")
                .containsEntry("wallet_uid", wallet);
        assertThat(transaction.get("request_id")).isNotNull();
        assertThat((BigDecimal) transaction.get("amount")).isEqualByComparingTo("100.00");
        assertThat((BigDecimal) transaction.get("fee")).isEqualByComparingTo("0");

        assertThat(transaction).containsEntry("payment_method_id", CARD)
                .containsEntry("payment_key", confirmed.getPaymentKey());
        assertThat(confirmed.getAmount()).isEqualByComparingTo("100.00");
        assertThat(confirmed.getCurrencyCode()).isEqualTo("USD");

        assertThat(rows(shard(SHARD_0), user) + rows(shard(SHARD_1), user)).isEqualTo(1);
    }

    @Test
    @DisplayName("given a confirmed deposit, when confirm repeats with the same offerToken, then 200 with the same"
            + " transaction and payment key, nothing new")
    void repeatedConfirmReturnsSameTransaction() {
        // given
        UUID user = UUID.randomUUID();
        String offerToken = depositOffer(user, createWallet(user), AMOUNT);
        TransactionConfirmResponseDto first = ok(confirmDeposit(user, offerToken));

        // when
        TransactionConfirmResponseDto second = ok(confirmDeposit(user, offerToken));

        // then
        assertThat(second).isEqualTo(first);
        assertThat(transactions(user)).isEqualTo(1);
        assertThat(second.getPaymentKey()).isEqualTo(first.getPaymentKey());
    }

    @Test
    @DisplayName("given the payload of one offer with the signature of another, when confirm, then 400"
            + " OFFER_TOKEN_INVALID and nothing written")
    void confirmRefusesForgedToken() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        String small = depositOffer(user, wallet, new BigDecimal("1.00"));
        String large = depositOffer(user, wallet, AMOUNT);
        String forged = large.substring(0, large.indexOf('.')) + small.substring(small.indexOf('.'));

        // when / then
        confirmDeposit(user, forged)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("OFFER_TOKEN_INVALID");
        assertThat(transactions(user)).isZero();
    }

    @Test
    @DisplayName("given another user's offerToken, when confirm, then 400 OFFER_TOKEN_INVALID and nothing written")
    void confirmRefusesForeignToken() {
        // given
        UUID owner = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        String offerToken = depositOffer(owner, createWallet(owner), AMOUNT);

        // when / then
        confirmDeposit(stranger, offerToken)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("OFFER_TOKEN_INVALID");
        assertThat(transactions(owner)).isZero();
        assertThat(transactions(stranger)).isZero();
    }

    @Test
    @DisplayName("given a deposit offerToken, when sent to the withdrawal confirm, then 400 OFFER_TOKEN_INVALID")
    void confirmRefusesTokenOfOtherType() {
        // given
        UUID user = UUID.randomUUID();
        String offerToken = depositOffer(user, createWallet(user), AMOUNT);

        // when / then
        confirmWithdrawal(user, offerToken)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("OFFER_TOKEN_INVALID");
        assertThat(transactions(user)).isZero();
    }

    @Test
    @DisplayName("given a PENDING deposit, when cancelled, then 200 FAILED, reason CANCELLED, the payment key kept")
    void cancelsDeposit() {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto confirmed = confirmed(user, createWallet(user), AMOUNT);

        // when
        TransactionConfirmResponseDto cancelled = ok(cancel(user, confirmed.getTransactionId()));

        // then
        assertThat(cancelled.getStatus()).isEqualTo(TransactionStatusDto.FAILED);
        Map<String, Object> row = jdbc.queryForMap("SELECT status, failure_reason, payment_key FROM transactions"
                + " WHERE uid = ? AND user_uid = ?", confirmed.getTransactionId(), user);
        assertThat(row).containsEntry("status", "FAILED").containsEntry("failure_reason", "CANCELLED")
                .containsEntry("payment_key", confirmed.getPaymentKey());
    }

    @Test
    @DisplayName("given a PENDING withdrawal of 100 with a 1.00 fee, when cancelled, then 200 FAILED and 101.00 back")
    void cancelRefundsWithdrawal() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, new BigDecimal("150.00"));
        UUID transactionId = confirmedWithdrawal(user, wallet, AMOUNT).getTransactionId();

        // when
        cancel(user, transactionId).expectStatus().isOk();

        // then
        assertThat(balance(wallet, user)).isEqualByComparingTo("150.00");
        assertThat(storedStatus(transactionId, user)).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("given a cancelled withdrawal, when cancelled again, then 409 TRANSACTION_NOT_CANCELLABLE and no second"
            + " refund")
    void secondCancelIsRefused() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, new BigDecimal("150.00"));
        UUID transactionId = confirmedWithdrawal(user, wallet, AMOUNT).getTransactionId();
        cancel(user, transactionId).expectStatus().isOk();

        // when / then
        cancel(user, transactionId)
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.error").isEqualTo("TRANSACTION_NOT_CANCELLABLE");
        assertThat(balance(wallet, user)).isEqualByComparingTo("150.00");
    }

    @Test
    @DisplayName("given a completed transfer, when cancelled, then 409 TRANSACTION_NOT_CANCELLABLE and the balances stay")
    void transferIsNotCancellable() {
        // given
        UUID user = UUID.randomUUID();
        UUID source = createWallet(user);
        UUID target = createWallet(user);
        fund(source, user, new BigDecimal("150.00"));
        UUID transactionId = confirmedTransfer(user, source, target, AMOUNT).getTransactionId();
        BigDecimal sourceAfter = balance(source, user);

        // when / then
        cancel(user, transactionId).expectStatus().isEqualTo(409);
        assertThat(balance(source, user)).isEqualByComparingTo(sourceAfter);
        assertThat(balance(target, user)).isEqualByComparingTo("100.00");
    }

    @Test
    @DisplayName("given another user's PENDING deposit, when cancelled, then 404 TRANSACTION_NOT_FOUND and it stays PENDING")
    void foreignCancelNotFound() {
        // given
        UUID owner = UUID.randomUUID();
        UUID transactionId = confirmed(owner, createWallet(owner), AMOUNT).getTransactionId();

        // when / then
        cancel(UUID.randomUUID(), transactionId)
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("TRANSACTION_NOT_FOUND");
        assertThat(storedStatus(transactionId, owner)).isEqualTo("PENDING");
    }

    private static int rows(JdbcTemplate shard, UUID user) {
        Integer count = shard.queryForObject("SELECT count(*) FROM transactions WHERE user_uid = ?", Integer.class, user);
        return count == null ? 0 : count;
    }
}
