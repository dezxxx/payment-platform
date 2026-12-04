package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.transaction.event.DepositFailed;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;

// without the breaker-never-opens profile: the breaker works with the settings of application.yml
// (window of 10 calls, opens from 5 calls at 50 % failures, only 5xx and broken connections count)
@ActiveProfiles(inheritProfiles = false)
@DisplayName("Kafka → bank through the breaker: 5xx opens it, an open breaker sends nothing, the bank's refusals do not count")
class BankCircuitBreakerIT extends IntegrationTest {

    private static final Duration QUIET = Duration.ofSeconds(3);

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    private CircuitBreaker bankBreaker;

    // the breaker stays open for 30 s: every test starts from a closed one
    @BeforeEach
    void closeBreaker() {
        bankBreaker = circuitBreakerRegistry.circuitBreaker("bank");
        bankBreaker.reset();
    }

    @Test
    @DisplayName("given the bank answers 500, when two deposits are retried, then the breaker opens after 5 failed calls and a third deposit never reaches the bank: DepositFailed PROVIDER_UNAVAILABLE")
    void serverErrorsOpenBreaker() {
        // given
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        answerServerErrors(6);
        sendDeposit(first);
        firstMessage(EventTopics.DEPOSIT_REQUESTED + "-dlt", first.toString());
        sendDeposit(second);
        await().atMost(KAFKA_WAIT).until(() -> bankBreaker.getState() == CircuitBreaker.State.OPEN);

        // when
        sendDeposit(third);

        // then
        DepositFailed failed = (DepositFailed) firstMessage(EventTopics.DEPOSIT_FAILED, third.toString()).value();
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        assertThat(BANK.callsFor(first.toString())).hasSize(3);
        assertThat(BANK.callsFor(second.toString())).hasSize(2);
        assertThat(BANK.callsFor(third.toString())).isEmpty();
    }

    @Test
    @DisplayName("given the bank refuses six deposits with 400, when they are consumed, then the breaker stays closed and the next deposit reaches the bank")
    void refusalsDoNotOpenBreaker() {
        // given
        for (int i = 0; i < 6; i++) {
            BANK.willAnswer(400, "{\"error\":\"LIMIT_EXCEEDED\",\"message\":\"Amount is over the limit of the payment method\"}");
            UUID refused = UUID.randomUUID();
            sendDeposit(refused);
            firstMessage(EventTopics.DEPOSIT_FAILED, refused.toString());
        }
        UUID accepted = UUID.randomUUID();

        // when
        sendDeposit(accepted);

        // then
        await().atMost(KAFKA_WAIT).until(() -> !BANK.callsFor(accepted.toString()).isEmpty());
        assertThat(bankBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, accepted.toString(), QUIET)).isTrue();
    }

    @Test
    @DisplayName("given a deposit got 500 and the breaker opens during its retries, when the retries end, then it is in deposit-requested-dlt and not FAILED: the bank may have created it on the first call")
    void unknownOutcomeStaysUnknownWhenBreakerOpens() {
        // given
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        answerServerErrors(6);
        sendDeposit(first);
        firstMessage(EventTopics.DEPOSIT_REQUESTED + "-dlt", first.toString());

        // when
        sendDeposit(second);

        // then
        firstMessage(EventTopics.DEPOSIT_REQUESTED + "-dlt", second.toString());
        assertThat(noMessage(EventTopics.DEPOSIT_FAILED, second.toString(), QUIET)).isTrue();
    }

    private static void answerServerErrors(int count) {
        for (int i = 0; i < count; i++) {
            BANK.willAnswer(500, null);
        }
    }

    private void sendDeposit(UUID transactionId) {
        kafkaTemplate.send(EventTopics.DEPOSIT_REQUESTED, transactionId.toString(),
                new DepositRequested(transactionId, UUID.randomUUID(), UUID.randomUUID(),
                        new BigDecimal("100.00"), new BigDecimal("102.50"), "USD"));
    }
}
