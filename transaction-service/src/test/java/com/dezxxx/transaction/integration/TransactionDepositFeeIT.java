package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.transaction.api.model.DepositInitRequestDto;
import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.api.model.TransactionInitResponseDto;
import com.dezxxx.transaction.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

// the platform's deposit fee is 0: a non-zero one shows whether the fee reaches every party
@TestPropertySource(properties = "transaction.fee.deposit=0.02")
@DisplayName("Deposit with a non-zero fee, against real shards and Kafka")
class TransactionDepositFeeIT extends IntegrationTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    @Test
    @DisplayName("given a deposit fee of 2 %, when a deposit of 100 goes init → confirm → SUCCESS, then the offer says"
            + " fee 2 and total 102, the confirm answer gives the provider 102, the transaction keeps fee 2,"
            + " and the wallet gets 100")
    void chargesTheFeeAndCreditsTheAmount() throws Exception {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);

        // when
        TransactionInitResponseDto offer = post(user, "/api/v1/transactions/deposit/init",
                new DepositInitRequestDto().walletUid(wallet).amount(AMOUNT).paymentMethodId(CARD).country("UKR"))
                .expectStatus().isOk()
                .expectBody(TransactionInitResponseDto.class)
                .returnResult()
                .getResponseBody();
        TransactionConfirmResponseDto confirmed = ok(confirmDeposit(user, offer.getOfferToken()));
        paymentStatusUpdated(confirmed.getTransactionId(), PaymentOutcome.SUCCESS, null);

        // then
        assertThat(offer.getFee()).isEqualByComparingTo("2.00");
        assertThat(offer.getTotal()).isEqualByComparingTo("102.00");
        assertThat(offer.getCurrencyCode()).isEqualTo("USD");
        assertThat(confirmed.getAmount()).isEqualByComparingTo("102.00");
        assertThat(confirmed.getCurrencyCode()).isEqualTo("USD");
        assertThat(confirmed.getPaymentMethodId()).isEqualTo(CARD);
        assertThat(confirmed.getCountry()).isEqualTo("UKR");
        assertThat(jdbc.queryForObject("SELECT fee FROM transactions WHERE uid = ? AND user_uid = ?",
                BigDecimal.class, confirmed.getTransactionId(), user)).isEqualByComparingTo("2.00");
        await().atMost(KAFKA_WAIT).until(() -> "COMPLETED".equals(storedStatus(confirmed.getTransactionId(), user)));
        assertThat(balance(wallet, user)).isEqualByComparingTo("100.00");
    }
}
