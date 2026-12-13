package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.config.KafkaConfig;
import com.dezxxx.transaction.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TransactionKafkaConsumer: the payment outcome from payment.status.updated against a real Kafka")
class TransactionKafkaIT extends IntegrationTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    private static final BigDecimal FUNDS = new BigDecimal("150.00");

    @Test
    @DisplayName("given a PENDING deposit, when SUCCESS arrives for its payment key, then COMPLETED and the wallet credited")
    void successCompletesDeposit() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        TransactionConfirmResponseDto confirmed = confirmed(user, wallet, AMOUNT);

        // when
        paymentStatusUpdated(confirmed.getPaymentKey(), PaymentOutcome.SUCCESS, null);

        // then
        awaitStatus(confirmed.getTransactionId(), user, "COMPLETED");
        assertThat(balance(wallet, user)).isEqualByComparingTo("100.00");
    }

    @Test
    @DisplayName("given a completed deposit, when SUCCESS comes again, then the wallet is credited once and the deposit"
            + " counted once")
    void repeatedOutcomeCreditsOnce() throws Exception {
        // given
        double finishedBefore = finished("DEPOSIT", "COMPLETED");
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        TransactionConfirmResponseDto confirmed = confirmed(user, wallet, AMOUNT);
        paymentStatusUpdated(confirmed.getPaymentKey(), PaymentOutcome.SUCCESS, null);
        awaitStatus(confirmed.getTransactionId(), user, "COMPLETED");

        // when
        paymentStatusUpdated(confirmed.getPaymentKey(), PaymentOutcome.SUCCESS, null);
        UUID marker = confirmed(user, wallet, AMOUNT).getPaymentKey();
        paymentStatusUpdated(confirmed.getPaymentKey().toString(), marker, PaymentOutcome.FAILED, "marker");

        // then: the marker behind the repeat in the same partition is done, so the repeat is done too
        await().atMost(KAFKA_WAIT).until(() -> "FAILED".equals(statusByKey(marker)));
        assertThat(balance(wallet, user)).isEqualByComparingTo("100.00");
        assertThat(finished("DEPOSIT", "COMPLETED")).isEqualTo(finishedBefore + 1);
    }

    @Test
    @DisplayName("given a PENDING deposit, when FAILED arrives, then FAILED with the reason, balance untouched")
    void failedFailsDeposit() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        TransactionConfirmResponseDto confirmed = confirmed(user, wallet, AMOUNT);

        // when
        paymentStatusUpdated(confirmed.getPaymentKey(), PaymentOutcome.FAILED, "Bank refused");

        // then
        awaitStatus(confirmed.getTransactionId(), user, "FAILED");
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM transactions WHERE uid = ? AND user_uid = ?",
                String.class, confirmed.getTransactionId(), user)).isEqualTo("Bank refused");
        assertThat(balance(wallet, user)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("given a PENDING withdrawal, when SUCCESS arrives, then COMPLETED and the debit stays")
    void successCompletesWithdrawal() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, FUNDS);
        TransactionConfirmResponseDto confirmed = confirmedWithdrawal(user, wallet, AMOUNT);

        // when
        paymentStatusUpdated(confirmed.getPaymentKey(), PaymentOutcome.SUCCESS, null);

        // then
        awaitStatus(confirmed.getTransactionId(), user, "COMPLETED");
        assertThat(balance(wallet, user)).isEqualByComparingTo("49.00");
    }

    @Test
    @DisplayName("given a PENDING withdrawal with a 1.00 fee, when FAILED arrives, then FAILED and amount + fee are back")
    void failedRefundsWithdrawal() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, FUNDS);
        TransactionConfirmResponseDto confirmed = confirmedWithdrawal(user, wallet, AMOUNT);

        // when
        paymentStatusUpdated(confirmed.getPaymentKey(), PaymentOutcome.FAILED, "Bank refused");

        // then
        awaitStatus(confirmed.getTransactionId(), user, "FAILED");
        assertThat(balance(wallet, user)).isEqualByComparingTo("150.00");
    }

    @Test
    @DisplayName("given a withdrawal cancelled and refunded, when SUCCESS arrives after all, then it stays FAILED, the"
            + " balance is not touched again and the inconsistency is counted")
    void successAfterCancelIsCounted() throws Exception {
        // given
        double before = inconsistent("WITHDRAWAL");
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, FUNDS);
        TransactionConfirmResponseDto confirmed = confirmedWithdrawal(user, wallet, AMOUNT);
        cancel(user, confirmed.getTransactionId()).expectStatus().isOk();

        // when
        paymentStatusUpdated(confirmed.getPaymentKey(), PaymentOutcome.SUCCESS, null);

        // then
        await().atMost(KAFKA_WAIT).until(() -> inconsistent("WITHDRAWAL") == before + 1);
        assertThat(storedStatus(confirmed.getTransactionId(), user)).isEqualTo("FAILED");
        assertThat(balance(wallet, user)).isEqualByComparingTo("150.00");
    }

    @Test
    @DisplayName("given an unknown payment key, when its outcome arrives, then without retries it is in"
            + " payment.status.updated.transaction-service.dlt and counted")
    void unknownPaymentKeyGoesToDlt() throws Exception {
        // given
        UUID paymentKey = UUID.randomUUID();

        // when
        paymentStatusUpdated(paymentKey, PaymentOutcome.SUCCESS, null);

        // then
        ConsumerRecord<String, Object> dead = firstMessage(KafkaConfig.PAYMENT_STATUS_UPDATED_DLT,
                paymentKey.toString());
        assertThat(((PaymentStatusUpdated) dead.value()).getPaymentKey()).isEqualTo(paymentKey);
        await().atMost(KAFKA_WAIT).untilAsserted(() -> assertThat(meterRegistry.get("transaction.events.dead.letter")
                .tag("topic", "payment.status.updated").counter().count()).isGreaterThanOrEqualTo(1));
    }

    @Test
    @DisplayName("given a PENDING deposit without the provider id, when SUCCESS arrives with it, then COMPLETED and provider_payment_id written in the same DB transaction")
    void outcomeFillsProviderPaymentId() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        TransactionConfirmResponseDto confirmed = confirmed(user, wallet, AMOUNT);
        UUID providerPaymentId = UUID.randomUUID();

        // when
        paymentStatusUpdated(confirmed.getPaymentKey().toString(), confirmed.getPaymentKey(), PaymentOutcome.SUCCESS,
                null, providerPaymentId);

        // then
        awaitStatus(confirmed.getTransactionId(), user, "COMPLETED");
        assertThat(storedProviderPaymentId(confirmed.getTransactionId(), user)).isEqualTo(providerPaymentId);
    }

    private void awaitStatus(UUID transactionId, UUID user, String status) {
        await().atMost(KAFKA_WAIT).until(() -> status.equals(storedStatus(transactionId, user)));
    }

    // both shards: as the consumer, the test knows only the key
    private String statusByKey(UUID paymentKey) {
        return jdbc.queryForList("SELECT status FROM transactions WHERE payment_key = ?", String.class, paymentKey)
                .stream().findFirst().orElse(null);
    }

    private double inconsistent(String type) {
        return meterRegistry.get("transaction.inconsistent").tag("type", type).counter().count();
    }
}
