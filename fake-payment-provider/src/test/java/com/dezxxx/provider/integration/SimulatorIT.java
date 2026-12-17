package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.PayoutDto;
import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.TransactionRequestDto;
import com.dezxxx.provider.api.model.TransactionRequestDto.MethodEnum;
import com.dezxxx.provider.integration.support.IntegrationTest;
import com.dezxxx.provider.simulator.SimulatorScheduler;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

@DisplayName("Payment network simulator: PENDING -> SUCCESS after the method's delay")
class SimulatorIT extends IntegrationTest {

    @Autowired
    private SimulatorScheduler simulator;

    private MerchantCredentialsDto shop;

    @BeforeEach
    void registerMerchant() {
        shop = register("shop-1");
    }

    @Test
    @DisplayName("given a card deposit older than 3 s, when the simulator runs, then SUCCESS, one OUTBOUND webhook to the notificationUrl with the event id in the body and one finished counter")
    void finishesDueCardDeposit() {
        // given
        UUID id = createDeposit(depositRequest("order-100", "500.00", MethodEnum.CARD).metadata(Map.of("userId", "user-1")));
        moveTransactionCreatedAtBack(id, 4);
        double finishedBefore = counterValue("provider.operations.finished", "type", "TRANSACTION", "status", "SUCCESS");

        // when
        simulator.finishDueOperations();

        // then
        assertThat(transactionStatus(id)).isEqualTo("SUCCESS");
        Map<String, Object> webhook = jdbc.queryForMap("SELECT direction, event_type, notification_url, delivered,"
                + " attempts, next_attempt_at IS NOT NULL AS due, payload ->> 'uid' AS operation,"
                + " payload ->> 'status' AS status, payload ->> 'transactionUid' AS transaction_uid,"
                + " payload ->> 'type' AS type, payload ->> 'eventId' = event_id::text AS same_event_id,"
                + " payload ->> 'occurredAt' IS NOT NULL AS has_occurred_at FROM webhooks");
        assertThat(webhook.get("direction")).isEqualTo("OUTBOUND");
        assertThat(webhook.get("event_type")).isEqualTo("TRANSACTION");
        assertThat(webhook.get("notification_url")).isEqualTo(FAKE_WEBHOOK_RECEIVER.url("/webhook/transaction"));
        assertThat(webhook.get("delivered")).isEqualTo(false);
        assertThat(webhook.get("attempts")).isEqualTo(0);
        assertThat(webhook.get("due")).isEqualTo(true);
        assertThat(webhook.get("operation")).isEqualTo(id.toString());
        assertThat(webhook.get("status")).isEqualTo("SUCCESS");
        assertThat(webhook.get("transaction_uid")).isEqualTo("order-100");
        assertThat(webhook.get("type")).isEqualTo("PAYMENT");
        assertThat(webhook.get("same_event_id")).isEqualTo(true);
        assertThat(webhook.get("has_occurred_at")).isEqualTo(true);
        assertThat(counterValue("provider.operations.finished", "type", "TRANSACTION", "status", "SUCCESS"))
                .isEqualTo(finishedBefore + 1);
    }

    @Test
    @DisplayName("given a card deposit of 2 s and a bank transfer of 10 s, when the simulator runs, then both stay PENDING: their delays 3 s and 15 s have not passed")
    void keepsOperationsBeforeTheirDelay() {
        // given
        UUID card = createDeposit(depositRequest("order-100", "500.00", MethodEnum.CARD));
        UUID transfer = createDeposit(depositRequest("order-101", "500.00", MethodEnum.BANK_TRANSFER));
        moveTransactionCreatedAtBack(card, 2);
        moveTransactionCreatedAtBack(transfer, 10);

        // when
        simulator.finishDueOperations();

        // then
        assertThat(transactionStatus(card)).isEqualTo("PENDING");
        assertThat(transactionStatus(transfer)).isEqualTo("PENDING");
        assertThat(countWebhooks("OUTBOUND", "TRANSACTION")).isZero();
    }

    @Test
    @DisplayName("given a bank transfer deposit and a payout older than 15 s, when the simulator runs, then both SUCCESS with one webhook each")
    void finishesDueBankTransferAndPayout() {
        // given
        UUID transfer = createDeposit(depositRequest("order-100", "500.00", MethodEnum.BANK_TRANSFER));
        UUID payout = asMerchant(shop).post().uri("/api/v1/payouts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(payoutRequest("payout-100", "1000.00"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(PayoutDto.class).returnResult().getResponseBody().getUid();
        moveTransactionCreatedAtBack(transfer, 16);
        movePayoutCreatedAtBack(payout, 16);

        // when
        simulator.finishDueOperations();

        // then
        assertThat(transactionStatus(transfer)).isEqualTo("SUCCESS");
        assertThat(payoutStatus(payout)).isEqualTo("SUCCESS");
        assertThat(countWebhooks("OUTBOUND", "TRANSACTION")).isEqualTo(1);
        assertThat(countWebhooks("OUTBOUND", "PAYOUT")).isEqualTo(1);
    }

    @Test
    @DisplayName("given a finished deposit, when the simulator runs again, then nothing changes and no second webhook: the outcome is set once")
    void finishesOperationOnlyOnce() {
        // given
        UUID id = createDeposit(depositRequest("order-100", "500.00", MethodEnum.CARD));
        moveTransactionCreatedAtBack(id, 4);
        simulator.finishDueOperations();

        // when
        simulator.finishDueOperations();

        // then
        assertThat(transactionStatus(id)).isEqualTo("SUCCESS");
        assertThat(countWebhooks("OUTBOUND", "TRANSACTION")).isEqualTo(1);
    }

    @Test
    @DisplayName("given 10 due deposits and two simulators running at the same moment, when both finish, then 10 OUTBOUND webhooks, not 20: each row is taken by one of them")
    void sharesWorkBetweenParallelSimulators() throws Exception {
        // given
        for (int i = 0; i < 10; i++) {
            moveTransactionCreatedAtBack(createDeposit(depositRequest("order-" + i, "10.00", MethodEnum.CARD)), 4);
        }
        CountDownLatch start = new CountDownLatch(1);

        // when
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<?>> runs = List.of(
                    pool.submit(() -> runSimulatorAfter(start)),
                    pool.submit(() -> runSimulatorAfter(start)));
            start.countDown();
            for (Future<?> run : runs) {
                run.get(30, TimeUnit.SECONDS);
            }
        }

        // then
        assertThat(countWebhooks("OUTBOUND", "TRANSACTION")).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions WHERE status = 'SUCCESS'", Integer.class))
                .isEqualTo(10);
    }

    private void runSimulatorAfter(CountDownLatch start) {
        try {
            start.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        }
        simulator.finishDueOperations();
    }

    private UUID createDeposit(TransactionRequestDto request) {
        return asMerchant(shop).post().uri("/api/v1/transactions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .exchange()
                .expectStatus().isCreated()
                .expectBody(TransactionDto.class).returnResult().getResponseBody().getUid();
    }
}
