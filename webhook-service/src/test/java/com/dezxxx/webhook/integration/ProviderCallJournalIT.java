package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.transaction.event.DepositFailed;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.WithdrawalFailed;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@DisplayName("Kafka → bank → provider_calls: a row before every call, the result after, the decision after the retries from the row")
class ProviderCallJournalIT extends IntegrationTest {

    private static final Duration QUIET = Duration.ofSeconds(3);

    private static final String WITHDRAWAL_DLT = EventTopics.WITHDRAWAL_REQUESTED + "-dlt";

    private static final String DEPOSIT_DLT = EventTopics.DEPOSIT_REQUESTED + "-dlt";

    private static final String UNAUTHORIZED = "{\"error\":\"UNAUTHORIZED\",\"message\":\"Wrong credentials\"}";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("given the bank creates the deposit, when it is consumed, then the row is ACCEPTED with the sent request and the bank's id")
    void acceptedDepositIsRecorded() {
        // given
        UUID transactionId = UUID.randomUUID();
        UUID providerOperationId = UUID.randomUUID();
        BANK.willAnswer(201, "{\"id\":\"" + providerOperationId + "\"}");

        // when
        sendDeposit(transactionId);

        // then
        Map<String, Object> row = rowWhen(transactionId, "ACCEPTED");
        assertThat(row).containsEntry("operation", "DEPOSIT")
                .containsEntry("provider_operation_id", providerOperationId)
                .containsEntry("provider_may_have_created", false)
                .containsEntry("attempts", 1)
                .containsEntry("external_id", transactionId.toString());
        assertThat(new BigDecimal((String) row.get("amount"))).isEqualByComparingTo("102.50");
    }

    @Test
    @DisplayName("given the bank refuses with 400, when the deposit is consumed, then the row is REFUSED with the bank's reason and DepositFailed carries it")
    void refusalIsRecorded() {
        // given
        UUID transactionId = UUID.randomUUID();
        BANK.willAnswer(400, "{\"error\":\"LIMIT_EXCEEDED\",\"message\":\"Amount is over the limit of the payment method\"}");

        // when
        sendDeposit(transactionId);

        // then
        DepositFailed failed = (DepositFailed) firstMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString()).value();
        assertThat(failed.getFailureReason()).startsWith("LIMIT_EXCEEDED");
        assertThat(rowWhen(transactionId, "REFUSED").get("last_error")).asString().startsWith("LIMIT_EXCEEDED");
    }

    @Test
    @DisplayName("given the bank answers 400 IDEMPOTENCY_CONFLICT, when the deposit is consumed, then it goes to the dead letters at once, never DepositFailed, and the row keeps the bank's answer: the operation exists at the bank")
    void idempotencyConflictGoesToDeadLetters() {
        // given
        UUID transactionId = UUID.randomUUID();
        BANK.willAnswer(400,
                "{\"error\":\"IDEMPOTENCY_CONFLICT\",\"message\":\"externalId is already used with other data\"}");

        // when
        sendDeposit(transactionId);

        // then
        firstMessage(DEPOSIT_DLT, transactionId.toString());
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString(), QUIET)).isTrue();
        Map<String, Object> row = rowWhen(transactionId, "DEAD_LETTERED");
        assertThat(row).containsEntry("provider_may_have_created", true).containsEntry("attempts", 1);
        assertThat(row.get("last_error")).asString().startsWith("IDEMPOTENCY_CONFLICT");
        assertThat(BANK.callsFor(transactionId.toString())).hasSize(1);
    }

    @Test
    @DisplayName("given a row left in CALLING by an unfinished call, when the bank then answers only 401, then the withdrawal goes to the dead letters, never WithdrawalFailed")
    void unfinishedCallIsNeverFailed() {
        // given
        UUID transactionId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO provider_calls (transaction_id, operation, request, status, attempts)
                VALUES (?, 'WITHDRAWAL', '{}', 'CALLING', 1)
                """, transactionId);
        answerUnauthorized(5);

        // when
        sendWithdrawal(transactionId);

        // then
        firstMessage(WITHDRAWAL_DLT, transactionId.toString());
        assertThat(noMessage(EventTopics.WITHDRAWAL_FAILED, transactionId.toString(), QUIET)).isTrue();
        Map<String, Object> row = rowWhen(transactionId, "DEAD_LETTERED");
        assertThat(row).containsEntry("provider_may_have_created", true)
                .containsEntry("attempts", 1 + BANK.callsFor(transactionId.toString()).size());
    }

    @Test
    @DisplayName("given the bank answers 500 and then only 401, when the retries end, then the withdrawal goes to the dead letters: the first call may have created it")
    void serverErrorThenUnauthorizedIsNeverFailed() {
        // given
        UUID transactionId = UUID.randomUUID();
        BANK.willAnswer(500, null);
        answerUnauthorized(5);

        // when
        sendWithdrawal(transactionId);

        // then
        firstMessage(WITHDRAWAL_DLT, transactionId.toString());
        assertThat(noMessage(EventTopics.WITHDRAWAL_FAILED, transactionId.toString(), QUIET)).isTrue();
        assertThat(rowWhen(transactionId, "DEAD_LETTERED")).containsEntry("provider_may_have_created", true);
    }

    @Test
    @DisplayName("given the bank answers only 401, when the retries end, then the row is FAILED_UNAVAILABLE and WithdrawalFailed PROVIDER_UNAVAILABLE returns the money")
    void onlyUnauthorizedFailsAsUnavailable() {
        // given
        UUID transactionId = UUID.randomUUID();
        answerUnauthorized(5);

        // when
        sendWithdrawal(transactionId);

        // then
        WithdrawalFailed failed = (WithdrawalFailed) firstMessage(EventTopics.WITHDRAWAL_FAILED,
                transactionId.toString()).value();
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        Map<String, Object> row = rowWhen(transactionId, "FAILED_UNAVAILABLE");
        assertThat(row).containsEntry("provider_may_have_created", false);
        assertThat(row.get("last_error")).asString().contains("401");
    }

    @Test
    @DisplayName("given a row FAILED_UNAVAILABLE, when the same withdrawal is read again, then the bank is not called and WithdrawalFailed PROVIDER_UNAVAILABLE goes out again")
    void failedAsUnavailableIsNotCalledAgain() {
        // given
        UUID transactionId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO provider_calls (transaction_id, operation, request, status, attempts)
                VALUES (?, 'WITHDRAWAL', '{}', 'FAILED_UNAVAILABLE', 3)
                """, transactionId);

        // when
        sendWithdrawal(transactionId);

        // then
        WithdrawalFailed failed = (WithdrawalFailed) firstMessage(EventTopics.WITHDRAWAL_FAILED,
                transactionId.toString()).value();
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        assertThat(BANK.callsFor(transactionId.toString())).isEmpty();
        assertThat(rowWhen(transactionId, "FAILED_UNAVAILABLE")).containsEntry("attempts", 3);
    }

    @Test
    @DisplayName("given an ACCEPTED deposit and a bank that now answers only 401, when the same event is read again, then the bank is not called and no DepositFailed goes out: the operation exists at the bank")
    void acceptedRepeatIsNeverFailed() {
        // given
        UUID transactionId = UUID.randomUUID();
        sendDeposit(transactionId);
        rowWhen(transactionId, "ACCEPTED");
        answerUnauthorized(5);

        // when
        sendDeposit(transactionId);

        // then
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString(), QUIET)).isTrue();
        assertThat(BANK.callsFor(transactionId.toString())).hasSize(1);
        assertThat(rowOf(transactionId)).containsEntry("status", "ACCEPTED").containsEntry("attempts", 1);
    }

    @Test
    @DisplayName("given a REFUSED withdrawal, when the same event is read again, then the bank is not called and WithdrawalFailed goes out again with the stored refusal")
    void refusedRepeatIsNotCalledAgain() {
        // given
        UUID transactionId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO provider_calls (transaction_id, operation, request, status, attempts, last_error)
                VALUES (?, 'WITHDRAWAL', '{}', 'REFUSED', 1, 'LIMIT_EXCEEDED: Amount is over the limit')
                """, transactionId);

        // when
        sendWithdrawal(transactionId);

        // then
        WithdrawalFailed failed = (WithdrawalFailed) firstMessage(EventTopics.WITHDRAWAL_FAILED,
                transactionId.toString()).value();
        assertThat(failed.getFailureReason()).startsWith("LIMIT_EXCEEDED");
        assertThat(BANK.callsFor(transactionId.toString())).isEmpty();
        assertThat(rowWhen(transactionId, "REFUSED")).containsEntry("attempts", 1);
    }

    @Test
    @DisplayName("given a DEAD_LETTERED deposit republished by support, when the bank then answers only 401, then it goes to the dead letters again, never DepositFailed: the first call may have created it")
    void deadLetteredRepeatIsNeverFailed() {
        // given
        UUID transactionId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO provider_calls (transaction_id, operation, request, status, attempts)
                VALUES (?, 'DEPOSIT', '{}', 'DEAD_LETTERED', 1)
                """, transactionId);
        answerUnauthorized(5);

        // when
        sendDeposit(transactionId);

        // then
        firstMessage(DEPOSIT_DLT, transactionId.toString());
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString(), QUIET)).isTrue();
        assertThat(rowWhen(transactionId, "DEAD_LETTERED")).containsEntry("provider_may_have_created", true);
    }

    private Map<String, Object> rowWhen(UUID transactionId, String status) {
        return await().atMost(KAFKA_WAIT)
                .until(() -> rowOf(transactionId), row -> row != null && status.equals(row.get("status")));
    }

    private Map<String, Object> rowOf(UUID transactionId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT status, operation, provider_may_have_created, provider_operation_id, attempts, last_error,
                       request ->> 'externalId' AS external_id, request ->> 'amount' AS amount
                FROM provider_calls
                WHERE transaction_id = ?
                """, transactionId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static void answerUnauthorized(int count) {
        for (int i = 0; i < count; i++) {
            BANK.willAnswer(401, UNAUTHORIZED);
        }
    }

    private void sendDeposit(UUID transactionId) {
        kafkaTemplate.send(EventTopics.DEPOSIT_REQUESTED, transactionId.toString(),
                new DepositRequested(transactionId, UUID.randomUUID(), UUID.randomUUID(),
                        new BigDecimal("100.00"), new BigDecimal("102.50"), "USD"));
    }

    private void sendWithdrawal(UUID transactionId) {
        kafkaTemplate.send(EventTopics.WITHDRAWAL_REQUESTED, transactionId.toString(),
                new WithdrawalRequested(transactionId, UUID.randomUUID(), UUID.randomUUID(),
                        new BigDecimal("50.00"), "USD"));
    }
}
