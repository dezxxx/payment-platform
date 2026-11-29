package com.dezxxx.webhook.unit.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.client.model.ErrorResponseDto;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.transaction.event.DepositCompleted;
import com.dezxxx.transaction.event.DepositFailed;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.WithdrawalFailed;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.config.BankProperties;
import com.dezxxx.webhook.config.NotificationProperties;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("FakePaymentProviderMapper: platform events to bank requests and bank answers to platform events")
class FakePaymentProviderMapperTest {

    private static final UUID TRANSACTION_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");
    private static final UUID USER_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d90");
    private static final UUID WALLET_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d91");
    private static final String TRANSACTION_URL = "http://webhook-service:8089/webhook/transaction";
    private static final String PAYOUT_URL = "http://webhook-service:8089/webhook/payout";

    private final FakePaymentProviderMapper mapper = new FakePaymentProviderMapper(
            new BankProperties("http://bank", "m_shop", "sk", "whsec", Duration.ofSeconds(2), Duration.ofSeconds(10),
                    TransactionRequestDto.MethodEnum.CARD),
            new NotificationProperties(TRANSACTION_URL, PAYOUT_URL));

    @Test
    @DisplayName("given a deposit of 100.00 with a fee, when mapping, then the bank charges the total 102.50 by card, externalId is our transactionId and userId goes in metadata")
    void mapsDepositToTransactionRequest() {
        // given
        DepositRequested event = new DepositRequested(TRANSACTION_ID, USER_ID, WALLET_ID,
                new BigDecimal("100.00"), new BigDecimal("102.50"), "USD");

        // when
        TransactionRequestDto request = mapper.toTransactionRequest(event);

        // then
        assertThat(request.getAmount()).isEqualByComparingTo("102.50");
        assertThat(request.getCurrency()).isEqualTo("USD");
        assertThat(request.getMethod()).isEqualTo(TransactionRequestDto.MethodEnum.CARD);
        assertThat(request.getExternalId()).isEqualTo(TRANSACTION_ID.toString());
        assertThat(request.getNotificationUrl()).isEqualTo(TRANSACTION_URL);
        assertThat(request.getMetadata()).containsExactly(Map.entry(FakePaymentProviderMapper.USER_ID, USER_ID.toString()));
    }

    @Test
    @DisplayName("given a withdrawal of 50.00, when mapping, then a payout of 50.00 to the payout webhook with our ids")
    void mapsWithdrawalToPayoutRequest() {
        // given
        WithdrawalRequested event = new WithdrawalRequested(TRANSACTION_ID, USER_ID, WALLET_ID,
                new BigDecimal("50.00"), "EUR");

        // when
        PayoutRequestDto request = mapper.toPayoutRequest(event);

        // then
        assertThat(request.getAmount()).isEqualByComparingTo("50.00");
        assertThat(request.getCurrency()).isEqualTo("EUR");
        assertThat(request.getExternalId()).isEqualTo(TRANSACTION_ID.toString());
        assertThat(request.getNotificationUrl()).isEqualTo(PAYOUT_URL);
        assertThat(request.getMetadata()).containsEntry(FakePaymentProviderMapper.USER_ID, USER_ID.toString());
    }

    @Test
    @DisplayName("given a SUCCESS webhook, when mapping, then DepositCompleted with the ids from externalId and metadata")
    void mapsSuccessWebhookToDepositCompleted() {
        // when
        DepositCompleted completed = mapper.toDepositCompleted(webhook(StatusUpdateDto.StatusEnum.SUCCESS, null));

        // then
        assertThat(completed.getTransactionId()).isEqualTo(TRANSACTION_ID);
        assertThat(completed.getUserId()).isEqualTo(USER_ID);
    }

    @Test
    @DisplayName("given a FAILED webhook with a reason, when mapping, then WithdrawalFailed carries that reason")
    void mapsFailedWebhookWithReason() {
        // when
        WithdrawalFailed failed = mapper.toWithdrawalFailed(webhook(StatusUpdateDto.StatusEnum.FAILED, "CARD_DECLINED"));

        // then
        assertThat(failed.getTransactionId()).isEqualTo(TRANSACTION_ID);
        assertThat(failed.getUserId()).isEqualTo(USER_ID);
        assertThat(failed.getFailureReason()).isEqualTo("CARD_DECLINED");
    }

    @Test
    @DisplayName("given a FAILED webhook without a reason, when mapping, then the reason says the bank gave none")
    void fillsMissingReason() {
        // when
        DepositFailed failed = mapper.toDepositFailed(webhook(StatusUpdateDto.StatusEnum.FAILED, null));

        // then
        assertThat(failed.getFailureReason()).isEqualTo("The bank gave no reason");
    }

    @Test
    @DisplayName("given a reason of 300 characters, when mapping, then it is cut to 256: failure_reason is VARCHAR(256) in transaction-service")
    void cutsLongReason() {
        // given
        DepositRequested event = new DepositRequested(TRANSACTION_ID, USER_ID, WALLET_ID,
                BigDecimal.ONE, BigDecimal.ONE, "USD");

        // when
        DepositFailed failed = mapper.toDepositFailed(event, "x".repeat(300));

        // then
        assertThat(failed.getFailureReason()).hasSize(256);
        assertThat(failed.getTransactionId()).isEqualTo(TRANSACTION_ID);
        assertThat(failed.getUserId()).isEqualTo(USER_ID);
    }

    @Test
    @DisplayName("given the bank's 400 with an error body, when reading the reason, then error and message joined")
    void readsRefusalReasonFromBody() {
        // given
        HttpClientErrorException refusal = badRequest(new ErrorResponseDto("LIMIT_EXCEEDED", "Card limit is 10000.00"));

        // when
        String reason = mapper.toRefusalReason(refusal);

        // then
        assertThat(reason).isEqualTo("LIMIT_EXCEEDED: Card limit is 10000.00");
    }

    @Test
    @DisplayName("given the bank's 400 with an empty body, when reading the reason, then the reason says the bank gave none")
    void readsRefusalWithoutBody() {
        // given
        HttpClientErrorException refusal = badRequest(null);

        // when
        String reason = mapper.toRefusalReason(refusal);

        // then
        assertThat(reason).isEqualTo("The bank gave no reason");
    }

    private static StatusUpdateDto webhook(StatusUpdateDto.StatusEnum status, String reason) {
        return new StatusUpdateDto(UUID.randomUUID(), status)
                .externalId(TRANSACTION_ID.toString())
                .reason(reason)
                .metadata(Map.of(FakePaymentProviderMapper.USER_ID, USER_ID.toString()));
    }

    // RestClient sets the body converter on a real answer; here it is set by hand
    private static HttpClientErrorException badRequest(ErrorResponseDto body) {
        JsonMapper jsonMapper = JsonMapper.builder().build();
        byte[] bytes = body == null ? new byte[0] : jsonMapper.writeValueAsBytes(body);
        HttpClientErrorException refusal = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request",
                HttpHeaders.EMPTY, bytes, StandardCharsets.UTF_8);
        refusal.setBodyConvertFunction(type -> bytes.length == 0 ? null : jsonMapper.readValue(bytes, ErrorResponseDto.class));
        return refusal;
    }
}
