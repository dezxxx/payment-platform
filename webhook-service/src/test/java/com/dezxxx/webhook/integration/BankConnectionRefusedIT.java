package com.dezxxx.webhook.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.transaction.event.DepositFailed;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.webhook.integration.support.IntegrationTest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@DisplayName("Kafka → bank that is down: a refused connection means the bank created nothing")
class BankConnectionRefusedIT extends IntegrationTest {

    // a port that was free a moment ago: nothing listens there, the connection is refused
    private static final int CLOSED_PORT = freePort();

    @DynamicPropertySource
    static void bankIsDown(DynamicPropertyRegistry registry) {
        registry.add("webhook.bank.url", () -> "http://localhost:" + CLOSED_PORT);
    }

    @Test
    @DisplayName("given nothing listens at the bank's address, when a deposit is consumed, then the JDK client's ConnectException counts as unavailable: retries, then DepositFailed PROVIDER_UNAVAILABLE")
    void refusedConnectionFailsDeposit() {
        // given
        UUID transactionId = UUID.randomUUID();
        double unavailableBefore = counted("webhook.bank.calls", "operation", "deposit", "result", "unavailable");

        // when
        kafkaTemplate.send(EventTopics.DEPOSIT_REQUESTED, transactionId.toString(),
                new DepositRequested(transactionId, UUID.randomUUID(), UUID.randomUUID(),
                        new BigDecimal("100.00"), new BigDecimal("102.50"), "USD"));

        // then
        DepositFailed failed = (DepositFailed) firstMessage(EventTopics.DEPOSIT_FAILED, transactionId.toString()).value();
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        assertThat(counted("webhook.bank.calls", "operation", "deposit", "result", "unavailable"))
                .isEqualTo(unavailableBefore + 3);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
