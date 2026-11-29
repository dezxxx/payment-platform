package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.transaction.event.DepositFailed;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.WithdrawalFailed;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.integration.support.FakeBank;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Kafka → bank: a request from transaction-service becomes a call to the bank, its answer an outcome in Kafka")
class BankRequestIT extends IntegrationTest {

    private static final Duration QUIET = Duration.ofSeconds(3);

    @Test
    @DisplayName("given a deposit of 100.00 with a 2.50 fee, when it is consumed, then the bank is asked to charge 102.50 with our credentials and nothing is published: the outcome comes by webhook")
    void depositAcceptedByBank() {
        // given
        UUID transactionId = UUID.randomUUID();
        double acceptedBefore = counted("webhook.bank.calls", "operation", "deposit", "result", "accepted");

        // when
        sendDeposit(transactionId);

        // then
        FakeBank.ReceivedCall call = firstCall(transactionId);
        assertThat(call.path()).isEqualTo("/api/v1/transactions");
        assertThat(call.authorization()).isEqualTo(basicAuth());
        assertThat(call.body()).contains("\"amount\":102.50", "\"currency\":\"USD\"", "\"method\":\"CARD\"",
                "/webhook/transaction");
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString(), QUIET)).isTrue();
        assertThat(counted("webhook.bank.calls", "operation", "deposit", "result", "accepted"))
                .isEqualTo(acceptedBefore + 1);
    }

    @Test
    @DisplayName("given a withdrawal, when it is consumed, then a payout is created at the bank with the payout webhook address")
    void withdrawalAcceptedByBank() {
        // given
        UUID transactionId = UUID.randomUUID();

        // when
        sendWithdrawal(transactionId);

        // then
        FakeBank.ReceivedCall call = firstCall(transactionId);
        assertThat(call.path()).isEqualTo("/api/v1/payouts");
        assertThat(call.body()).contains("\"amount\":50.00", "/webhook/payout");
        assertThat(noMessage(EventTopics.WITHDRAWAL_FAILED, transactionId.toString(), QUIET)).isTrue();
    }

    @Test
    @DisplayName("given the bank refuses with 400 LIMIT_EXCEEDED, when the deposit is consumed, then DepositFailed with the bank's reason, after one call")
    void refusalEndsDeposit() {
        // given
        UUID transactionId = UUID.randomUUID();
        BANK.willAnswer(400, "{\"error\":\"LIMIT_EXCEEDED\",\"message\":\"Card limit is 10000.00\"}");

        // when
        sendDeposit(transactionId);

        // then
        DepositFailed failed = (DepositFailed) firstMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString()).value();
        assertThat(failed.getFailureReason()).isEqualTo("LIMIT_EXCEEDED: Card limit is 10000.00");
        assertThat(BANK.callsFor(transactionId.toString())).hasSize(1);
    }

    @Test
    @DisplayName("given the bank answers 401 every time, when the withdrawal is consumed, then 1 call + 2 retries and WithdrawalFailed PROVIDER_UNAVAILABLE: transaction-service returns the money")
    void unavailableBankFailsWithdrawal() {
        // given
        UUID transactionId = UUID.randomUUID();
        double failuresBefore = counted("webhook.bank.unavailable.failures", "operation", "withdrawal");
        BANK.willAnswer(401, null);
        BANK.willAnswer(401, null);
        BANK.willAnswer(401, null);

        // when
        sendWithdrawal(transactionId);

        // then
        WithdrawalFailed failed = (WithdrawalFailed) firstMessage(EventTopics.WITHDRAWAL_FAILED,
                transactionId.toString()).value();
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        assertThat(BANK.callsFor(transactionId.toString())).hasSize(3);
        assertThat(counted("webhook.bank.unavailable.failures", "operation", "withdrawal"))
                .isEqualTo(failuresBefore + 1);
    }

    @Test
    @DisplayName("given the bank refuses the withdrawal with 400 LIMIT_EXCEEDED, when it is consumed," +
            " then WithdrawalFailed with the bank's reason, after one call to /api/v1/payouts, and the refusal counted")
    void refusalEndsWithdraw () {

        // given
        UUID transactionId = UUID.randomUUID();
        double refusedBefore = counted("webhook.bank.calls", "operation", "withdrawal", "result", "refused");
        BANK.willAnswer(400,  "{\"error\":\"LIMIT_EXCEEDED\",\"message\":\"Amount is over the limit of the payment method\"}");

        //when
        sendWithdrawal(transactionId);

        //than
        WithdrawalFailed failed = (WithdrawalFailed) firstMessage(EventTopics.WITHDRAWAL_FAILED, transactionId.toString()).value();
        assertThat(failed.getFailureReason()).isEqualTo("LIMIT_EXCEEDED: Amount is over the limit of the payment method");
        List<FakeBank.ReceivedCall> calls = BANK.callsFor(transactionId.toString());
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst().path()).isEqualTo("/api/v1/payouts");
        assertThat(counted("webhook.bank.calls", "operation", "withdrawal", "result", "refused"))
                .isEqualTo(refusedBefore + 1);
    }

    @Test
    @DisplayName("given the bank answers 401 once and then accepts, when the deposit is consumed, then the retry goes through and nothing fails")
    void retryAfterUnavailableSucceeds() {
        // given
        UUID transactionId = UUID.randomUUID();
        BANK.willAnswer(401, null);

        // when
        sendDeposit(transactionId);

        // then
        await().atMost(KAFKA_WAIT).until(() -> BANK.callsFor(transactionId.toString()).size() == 2);
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString(), QUIET)).isTrue();
    }

    @Test
    @DisplayName("given the first answer is later than the read timeout, when the deposit is consumed, then the same externalId is sent again and the second answer is taken: no FAILED while the outcome is unknown")
    void readTimeoutRepeatsSameRequest() {
        // given
        UUID transactionId = UUID.randomUUID();
        BANK.willAnswerAfter(Duration.ofSeconds(5));

        // when
        sendDeposit(transactionId);

        // then
        await().atMost(KAFKA_WAIT).until(() -> BANK.callsFor(transactionId.toString()).size() == 2);
        List<FakeBank.ReceivedCall> calls = BANK.callsFor(transactionId.toString());
        assertThat(calls.get(0).body()).isEqualTo(calls.get(1).body());
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString(), QUIET)).isTrue();
        assertThat(counted("webhook.bank.calls", "operation", "deposit", "result", "unknown")).isPositive();
    }

    @Test
    @DisplayName("given the bank answers 500 every time, when the deposit is consumed, then after the retries the request is in deposit-requested-dlt and no DepositFailed: the bank may have created it")
    void unknownOutcomeGoesToDlt() {
        // given
        UUID transactionId = UUID.randomUUID();
        double deadBefore = counted("webhook.events.dead.letter", "topic", EventTopics.DEPOSIT_REQUESTED);
        BANK.willAnswer(500, null);
        BANK.willAnswer(500, null);
        BANK.willAnswer(500, null);

        // when
        sendDeposit(transactionId);

        // then
        ConsumerRecord<String, Object> dead = firstMessage(EventTopics.DEPOSIT_REQUESTED + "-dlt",
                transactionId.toString());
        assertThat(((DepositRequested) dead.value()).getTransactionId()).isEqualTo(transactionId);
        assertThat(BANK.callsFor(transactionId.toString())).hasSize(3);
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString(), QUIET)).isTrue();
        assertThat(counted("webhook.events.dead.letter", "topic", EventTopics.DEPOSIT_REQUESTED))
                .isEqualTo(deadBefore + 1);
    }

    @Test
    @DisplayName("given a message that is not a DepositRequested, when it is consumed, then it goes to deposit-requested-dlt at once and the bank is not called")
    void brokenMessageGoesToDlt() {
        // given
        String key = UUID.randomUUID().toString();

        // when
        sendRawBytes(EventTopics.DEPOSIT_REQUESTED, key, "not avro".getBytes(StandardCharsets.UTF_8));

        // then
        assertThat(firstMessage(EventTopics.DEPOSIT_REQUESTED + "-dlt", key).key()).isEqualTo(key);
        assertThat(BANK.callsFor(key)).isEmpty();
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

    private static FakeBank.ReceivedCall firstCall(UUID transactionId) {
        await().atMost(KAFKA_WAIT).until(() -> !BANK.callsFor(transactionId.toString()).isEmpty());
        return BANK.callsFor(transactionId.toString()).getFirst();
    }

    private static String basicAuth() {
        return "Basic " + Base64.getEncoder()
                .encodeToString((MERCHANT_ID + ":" + SECRET_KEY).getBytes(StandardCharsets.UTF_8));
    }

    private static void sendRawBytes(String topic, String key, byte[] value) {
        Properties config = new Properties();
        config.putAll(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class));
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(config)) {
            producer.send(new ProducerRecord<>(topic, key, value));
        }
    }
}
