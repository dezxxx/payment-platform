package com.dezxxx.webhook.unit.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.transaction.event.DepositCompleted;
import com.dezxxx.transaction.event.DepositFailed;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.WithdrawalCompleted;
import com.dezxxx.transaction.event.WithdrawalFailed;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.config.BankProperties;
import com.dezxxx.webhook.config.NotificationProperties;
import com.dezxxx.webhook.exception.BankOutcomeUnknownException;
import com.dezxxx.webhook.exception.BankUnavailableException;
import com.dezxxx.webhook.kafka.OutcomeKafkaProducer;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.specific.SpecificRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

@ExtendWith(MockitoExtension.class)
@DisplayName("FakePaymentProviderAdapter: how a bank answer ends the request, and which outcome goes to Kafka")
class FakePaymentProviderAdapterTest {

    private static final UUID TRANSACTION_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");
    private static final UUID USER_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d90");
    private static final UUID WALLET_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d91");

    @Mock
    private TransactionsApi transactionsApi;

    @Mock
    private PayoutsApi payoutsApi;

    @Mock
    private OutcomeKafkaProducer outcomeKafkaProducer;

    @Mock
    private WebhookMetrics metrics;

    private CircuitBreaker bankCircuitBreaker;

    private FakePaymentProviderAdapter adapter;

    @BeforeEach
    void setUp() {
        FakePaymentProviderMapper mapper = new FakePaymentProviderMapper(
                new BankProperties("http://bank", "m_shop", "sk", "whsec", Duration.ofSeconds(2),
                        Duration.ofSeconds(10), TransactionRequestDto.MethodEnum.CARD),
                new NotificationProperties("http://ws/webhook/transaction", "http://ws/webhook/payout"));
        bankCircuitBreaker = CircuitBreaker.ofDefaults("bank");
        adapter = new FakePaymentProviderAdapter(transactionsApi, payoutsApi, mapper, outcomeKafkaProducer,
                bankCircuitBreaker, metrics);
    }

    @Test
    @DisplayName("given the bank accepts the deposit, when requesting it, then nothing goes to Kafka: the outcome comes by webhook")
    void acceptedDepositWaitsForWebhook() {
        // when
        adapter.requestDeposit(deposit());

        // then
        verify(transactionsApi).createTransaction(any(TransactionRequestDto.class));
        verify(metrics).bankAccepted(WebhookMetrics.DEPOSIT);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank refuses the deposit with 400, when requesting it, then DepositFailed with the bank's reason ends the operation")
    void refusedDepositPublishesFailure() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(badRequest());

        // when
        adapter.requestDeposit(deposit());

        // then
        DepositFailed failed = (DepositFailed) publishedTo(EventTopics.DEPOSIT_FAILED);
        assertThat(failed.getTransactionId()).isEqualTo(TRANSACTION_ID);
        assertThat(failed.getUserId()).isEqualTo(USER_ID);
        assertThat(failed.getFailureReason()).isEqualTo("The bank gave no reason");
        verify(metrics).bankRefused(WebhookMetrics.DEPOSIT);
    }

    @Test
    @DisplayName("given the bank refuses the withdrawal with 400, when requesting it, then WithdrawalFailed: transaction-service returns the money")
    void refusedWithdrawalPublishesFailure() {
        // given
        when(payoutsApi.createPayout(any(PayoutRequestDto.class))).thenThrow(badRequest());

        // when
        adapter.requestWithdrawal(withdrawal());

        // then
        WithdrawalFailed failed = (WithdrawalFailed) publishedTo(EventTopics.WITHDRAWAL_FAILED);
        assertThat(failed.getTransactionId()).isEqualTo(TRANSACTION_ID);
        verify(metrics).bankRefused(WebhookMetrics.WITHDRAWAL);
    }

    @Test
    @DisplayName("given the bank accepts the withdrawal, when requesting it, then the payout is created and nothing goes to Kafka")
    void acceptedWithdrawalWaitsForWebhook() {
        // when
        adapter.requestWithdrawal(withdrawal());

        // then
        verify(payoutsApi).createPayout(any(PayoutRequestDto.class));
        verify(metrics).bankAccepted(WebhookMetrics.WITHDRAWAL);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank answers 401, when requesting a deposit, then BankUnavailableException: the bank created nothing")
    void unauthorizedMeansUnavailable() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(HttpClientErrorException.create(
                HttpStatus.UNAUTHORIZED, "Unauthorized", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankUnavailableException.class);
        verify(metrics).bankUnavailable(WebhookMetrics.DEPOSIT);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the connection is refused, when requesting a deposit, then BankUnavailableException: the request never reached the bank")
    void refusedConnectionMeansUnavailable() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new ConnectException("Connection refused")));

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankUnavailableException.class);
        verify(metrics).bankUnavailable(WebhookMetrics.DEPOSIT);
    }

    @Test
    @DisplayName("given the read times out, when requesting a deposit, then BankOutcomeUnknownException: the bank may have created it")
    void readTimeoutMeansOutcomeUnknown() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")));

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankOutcomeUnknownException.class);
        verify(metrics).bankOutcomeUnknown(WebhookMetrics.DEPOSIT);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank answers 500, when requesting a withdrawal, then BankOutcomeUnknownException and no failure is published")
    void serverErrorMeansOutcomeUnknown() {
        // given
        when(payoutsApi.createPayout(any())).thenThrow(HttpServerErrorException.create(
                HttpStatus.INTERNAL_SERVER_ERROR, "Server Error", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));

        // when, then
        assertThatThrownBy(() -> adapter.requestWithdrawal(withdrawal()))
                .isInstanceOf(BankOutcomeUnknownException.class);
        verify(metrics).bankOutcomeUnknown(WebhookMetrics.WITHDRAWAL);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank answered 500, when it accepts the retry, then the transaction is marked unknown in between and unmarked after")
    void unknownOutcomeMarkLivesUntilAnswer() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(HttpServerErrorException.create(
                HttpStatus.INTERNAL_SERVER_ERROR, "Server Error", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8))
                .thenReturn(null);
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankOutcomeUnknownException.class);
        assertThat(adapter.isOutcomeUnknown(TRANSACTION_ID)).isTrue();

        // when
        adapter.requestDeposit(deposit());

        // then
        assertThat(adapter.isOutcomeUnknown(TRANSACTION_ID)).isFalse();
    }

    @Test
    @DisplayName("given a transaction marked unknown, when its retries end, then forgetOutcome removes the mark")
    void forgetsOutcomeAfterRetries() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")));
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankOutcomeUnknownException.class);

        // when
        adapter.forgetOutcome(TRANSACTION_ID);

        // then
        assertThat(adapter.isOutcomeUnknown(TRANSACTION_ID)).isFalse();
    }

    @Test
    @DisplayName("given the breaker is open, when requesting a deposit, then the bank is not called and BankUnavailableException")
    void openBreakerDoesNotCallBank() {
        // given
        bankCircuitBreaker.transitionToOpenState();

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankUnavailableException.class);
        verify(transactionsApi, never()).createTransaction(any());
        verify(metrics).bankUnavailable(WebhookMetrics.DEPOSIT);
    }

    @Test
    @DisplayName("given the retries are over, when failing the deposit, then DepositFailed PROVIDER_UNAVAILABLE and its counter")
    void failsDepositAsBankUnavailable() {
        // when
        adapter.failDepositAsBankUnavailable(deposit());

        // then
        DepositFailed failed = (DepositFailed) publishedTo(EventTopics.DEPOSIT_FAILED);
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        verify(metrics).failedAsBankUnavailable(WebhookMetrics.DEPOSIT);
    }

    @Test
    @DisplayName("given the retries are over, when failing the withdrawal, then WithdrawalFailed PROVIDER_UNAVAILABLE and its counter")
    void failsWithdrawalAsBankUnavailable() {
        // when
        adapter.failWithdrawalAsBankUnavailable(withdrawal());

        // then
        WithdrawalFailed failed = (WithdrawalFailed) publishedTo(EventTopics.WITHDRAWAL_FAILED);
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        verify(metrics).failedAsBankUnavailable(WebhookMetrics.WITHDRAWAL);
    }

    @Test
    @DisplayName("given a SUCCESS transaction webhook, when applying it, then DepositCompleted keyed by the transactionId")
    void successWebhookCompletesDeposit() {
        // when
        adapter.applyTransactionOutcome(webhook(StatusUpdateDto.StatusEnum.SUCCESS));

        // then
        DepositCompleted completed = (DepositCompleted) publishedTo(EventTopics.DEPOSIT_COMPLETED);
        assertThat(completed.getTransactionId()).isEqualTo(TRANSACTION_ID);
        assertThat(completed.getUserId()).isEqualTo(USER_ID);
    }

    @Test
    @DisplayName("given a FAILED transaction webhook, when applying it, then DepositFailed")
    void failedWebhookFailsDeposit() {
        // when
        adapter.applyTransactionOutcome(webhook(StatusUpdateDto.StatusEnum.FAILED));

        // then
        assertThat(publishedTo(EventTopics.DEPOSIT_FAILED)).isInstanceOf(DepositFailed.class);
    }

    @Test
    @DisplayName("given a SUCCESS payout webhook, when applying it, then WithdrawalCompleted")
    void successWebhookCompletesWithdrawal() {
        // when
        adapter.applyPayoutOutcome(webhook(StatusUpdateDto.StatusEnum.SUCCESS));

        // then
        assertThat(publishedTo(EventTopics.WITHDRAWAL_COMPLETED)).isInstanceOf(WithdrawalCompleted.class);
    }

    @Test
    @DisplayName("given a FAILED payout webhook, when applying it, then WithdrawalFailed")
    void failedWebhookFailsWithdrawal() {
        // when
        adapter.applyPayoutOutcome(webhook(StatusUpdateDto.StatusEnum.FAILED));

        // then
        assertThat(publishedTo(EventTopics.WITHDRAWAL_FAILED)).isInstanceOf(WithdrawalFailed.class);
    }

    private SpecificRecord publishedTo(String topic) {
        ArgumentCaptor<SpecificRecord> outcome = ArgumentCaptor.forClass(SpecificRecord.class);
        verify(outcomeKafkaProducer).sendAndAwaitAck(eq(topic), eq(TRANSACTION_ID), outcome.capture());
        verify(outcomeKafkaProducer).sendAndAwaitAck(anyString(), any(UUID.class), any(SpecificRecord.class));
        return outcome.getValue();
    }

    private static DepositRequested deposit() {
        return new DepositRequested(TRANSACTION_ID, USER_ID, WALLET_ID, new BigDecimal("100.00"),
                new BigDecimal("102.50"), "USD");
    }

    private static WithdrawalRequested withdrawal() {
        return new WithdrawalRequested(TRANSACTION_ID, USER_ID, WALLET_ID, new BigDecimal("50.00"), "USD");
    }

    private static StatusUpdateDto webhook(StatusUpdateDto.StatusEnum status) {
        return new StatusUpdateDto(UUID.randomUUID(), status)
                .externalId(TRANSACTION_ID.toString())
                .metadata(Map.of(FakePaymentProviderMapper.USER_ID, USER_ID.toString()));
    }

    // without a body the refusal reason falls back to "The bank gave no reason"
    private static HttpClientErrorException badRequest() {
        HttpClientErrorException refusal = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request",
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
        refusal.setBodyConvertFunction(type -> null);
        return refusal;
    }
}
