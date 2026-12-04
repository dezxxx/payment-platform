package com.dezxxx.webhook.unit.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import com.dezxxx.provider.client.model.ErrorResponseDto;
import com.dezxxx.provider.client.model.PayoutDto;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.provider.client.model.TransactionDto;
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
import com.dezxxx.webhook.entity.ProviderCall;
import com.dezxxx.webhook.entity.ProviderCallStatus;
import com.dezxxx.webhook.exception.BankOutcomeUnknownException;
import com.dezxxx.webhook.exception.BankUnavailableException;
import com.dezxxx.webhook.exception.ProviderIdempotencyConflictException;
import com.dezxxx.webhook.kafka.OutcomeKafkaProducer;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.ProviderCallRepository;
import com.dezxxx.webhook.repository.ProviderWebhookRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.apache.avro.specific.SpecificRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("FakePaymentProviderAdapter: how a bank answer ends the request, what goes to provider_calls and to Kafka")
class FakePaymentProviderAdapterTest {

    private static final UUID TRANSACTION_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");
    private static final UUID USER_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d90");
    private static final UUID WALLET_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d91");
    private static final UUID PROVIDER_OPERATION_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d92");
    private static final long WEBHOOK_ID = 7L;

    @Mock
    private TransactionsApi transactionsApi;

    @Mock
    private PayoutsApi payoutsApi;

    @Mock
    private OutcomeKafkaProducer outcomeKafkaProducer;

    @Mock
    private WebhookMetrics metrics;

    @Mock
    private ProviderCallRepository providerCallRepository;

    @Mock
    private ProviderWebhookRepository providerWebhookRepository;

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
                bankCircuitBreaker, metrics, providerCallRepository, providerWebhookRepository,
                JsonMapper.builder().build());
    }

    @Test
    @DisplayName("given the bank accepts the deposit, when requesting it, then CALLING with the request before the call, ACCEPTED with the bank's id after, nothing in Kafka")
    void acceptedDepositWaitsForWebhook() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenReturn(ResponseEntity.status(HttpStatus.CREATED).body(new TransactionDto().id(PROVIDER_OPERATION_ID)));

        // when
        adapter.requestDeposit(deposit());

        // then
        InOrder order = inOrder(providerCallRepository, transactionsApi);
        order.verify(providerCallRepository).startCall(eq(TRANSACTION_ID), eq("DEPOSIT"),
                contains(TRANSACTION_ID.toString()));
        order.verify(transactionsApi).createTransaction(any(TransactionRequestDto.class));
        order.verify(providerCallRepository).markAccepted(TRANSACTION_ID, PROVIDER_OPERATION_ID);
        verify(metrics).bankAccepted(WebhookMetrics.DEPOSIT);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank accepts the withdrawal, when requesting it, then the payout is ACCEPTED and nothing goes to Kafka")
    void acceptedWithdrawalWaitsForWebhook() {
        // given
        when(payoutsApi.createPayout(any()))
                .thenReturn(ResponseEntity.status(HttpStatus.CREATED).body(new PayoutDto().id(PROVIDER_OPERATION_ID)));

        // when
        adapter.requestWithdrawal(withdrawal());

        // then
        verify(providerCallRepository).startCall(eq(TRANSACTION_ID), eq("WITHDRAWAL"), anyString());
        verify(providerCallRepository).markAccepted(TRANSACTION_ID, PROVIDER_OPERATION_ID);
        verify(metrics).bankAccepted(WebhookMetrics.WITHDRAWAL);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank refuses the deposit with 400, when requesting it, then REFUSED is written first and DepositFailed with the bank's reason after")
    void refusedDepositPublishesFailure() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(badRequest());

        // when
        adapter.requestDeposit(deposit());

        // then
        InOrder order = inOrder(providerCallRepository, outcomeKafkaProducer);
        order.verify(providerCallRepository).markRefused(TRANSACTION_ID, "The bank gave no reason");
        order.verify(outcomeKafkaProducer).sendAndAwaitAck(eq(EventTopics.DEPOSIT_FAILED), eq(TRANSACTION_ID),
                any(SpecificRecord.class));
        DepositFailed failed = (DepositFailed) publishedTo(EventTopics.DEPOSIT_FAILED);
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
    @DisplayName("given the bank answers 400 IDEMPOTENCY_CONFLICT, when requesting a deposit, then UNKNOWN with the bank's answer and ProviderIdempotencyConflictException, never DepositFailed: the operation exists at the bank")
    void idempotencyConflictIsNotRefusal() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(badRequest(new ErrorResponseDto()
                .error("IDEMPOTENCY_CONFLICT").message("externalId is already used with other data")));

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit()))
                .isInstanceOf(ProviderIdempotencyConflictException.class);
        verify(providerCallRepository).markOutcomeUnknown(TRANSACTION_ID,
                "IDEMPOTENCY_CONFLICT: externalId is already used with other data");
        verify(providerCallRepository, never()).markRefused(any(), anyString());
        verify(metrics, never()).bankRefused(anyString());
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank answers 401, when requesting a deposit, then NOT_REACHED and BankUnavailableException: the bank created nothing")
    void unauthorizedMeansUnavailable() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(HttpClientErrorException.create(
                HttpStatus.UNAUTHORIZED, "Unauthorized", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankUnavailableException.class);
        verify(providerCallRepository).markNotReached(eq(TRANSACTION_ID), contains("401"));
        verify(metrics).bankUnavailable(WebhookMetrics.DEPOSIT);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the connection is refused, when requesting a deposit, then NOT_REACHED and BankUnavailableException: the request never reached the bank")
    void refusedConnectionMeansUnavailable() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new ConnectException("Connection refused")));

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankUnavailableException.class);
        verify(providerCallRepository).markNotReached(eq(TRANSACTION_ID), anyString());
        verify(metrics).bankUnavailable(WebhookMetrics.DEPOSIT);
    }

    @Test
    @DisplayName("given the read times out, when requesting a deposit, then UNKNOWN with the flag and BankOutcomeUnknownException: the bank may have created it")
    void readTimeoutMeansOutcomeUnknown() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")));

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankOutcomeUnknownException.class);
        verify(providerCallRepository).markOutcomeUnknown(eq(TRANSACTION_ID), contains("I/O error"));
        verify(metrics).bankOutcomeUnknown(WebhookMetrics.DEPOSIT);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the bank answers 500, when requesting a withdrawal, then UNKNOWN and no failure is published")
    void serverErrorMeansOutcomeUnknown() {
        // given
        when(payoutsApi.createPayout(any())).thenThrow(HttpServerErrorException.create(
                HttpStatus.INTERNAL_SERVER_ERROR, "Server Error", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));

        // when, then
        assertThatThrownBy(() -> adapter.requestWithdrawal(withdrawal()))
                .isInstanceOf(BankOutcomeUnknownException.class);
        verify(providerCallRepository).markOutcomeUnknown(eq(TRANSACTION_ID), contains("500"));
        verify(metrics).bankOutcomeUnknown(WebhookMetrics.WITHDRAWAL);
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the breaker is open, when requesting a deposit, then the bank is not called, NOT_REACHED and BankUnavailableException")
    void openBreakerDoesNotCallBank() {
        // given
        bankCircuitBreaker.transitionToOpenState();

        // when, then
        assertThatThrownBy(() -> adapter.requestDeposit(deposit())).isInstanceOf(BankUnavailableException.class);
        verify(transactionsApi, never()).createTransaction(any());
        verify(providerCallRepository).markNotReached(eq(TRANSACTION_ID), anyString());
        verify(metrics).bankUnavailable(WebhookMetrics.DEPOSIT);
    }

    @Test
    @DisplayName("given the row is FAILED_UNAVAILABLE, when the deposit is read again, then the bank is not called and DepositFailed PROVIDER_UNAVAILABLE goes out again")
    void failedAsUnavailableIsNotCalledAgain() {
        // given
        rowIs(ProviderCallStatus.FAILED_UNAVAILABLE, false);

        // when
        adapter.requestDeposit(deposit());

        // then
        verify(transactionsApi, never()).createTransaction(any());
        verify(providerCallRepository, never()).startCall(any(), anyString(), anyString());
        DepositFailed failed = (DepositFailed) publishedTo(EventTopics.DEPOSIT_FAILED);
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
    }

    @Test
    @DisplayName("given the row is ACCEPTED, when the deposit is read again, then the bank is not called, the row is not touched and nothing goes to Kafka: the outcome comes by webhook")
    void acceptedIsNotCalledAgain() {
        // given
        rowIs(ProviderCallStatus.ACCEPTED, false);

        // when
        adapter.requestDeposit(deposit());

        // then
        verify(transactionsApi, never()).createTransaction(any());
        verify(providerCallRepository, never()).startCall(any(), anyString(), anyString());
        verifyNoInteractions(outcomeKafkaProducer);
    }

    @Test
    @DisplayName("given the row is REFUSED, when the withdrawal is read again, then the bank is not called and WithdrawalFailed goes out again with the stored refusal")
    void refusedIsNotCalledAgain() {
        // given
        ProviderCall call = mock(ProviderCall.class);
        when(call.getStatus()).thenReturn(ProviderCallStatus.REFUSED);
        when(call.getLastError()).thenReturn("LIMIT_EXCEEDED: Amount is over the limit of the payment method");
        when(providerCallRepository.findById(TRANSACTION_ID)).thenReturn(Optional.of(call));

        // when
        adapter.requestWithdrawal(withdrawal());

        // then
        verify(payoutsApi, never()).createPayout(any());
        verify(providerCallRepository, never()).startCall(any(), anyString(), anyString());
        WithdrawalFailed failed = (WithdrawalFailed) publishedTo(EventTopics.WITHDRAWAL_FAILED);
        assertThat(failed.getFailureReason()).startsWith("LIMIT_EXCEEDED");
    }

    @Test
    @DisplayName("given NOT_REACHED without the flag, when asking after the retries, then the bank surely created nothing")
    void notReachedRowMeansNothingCreated() {
        // given
        rowIs(ProviderCallStatus.NOT_REACHED, false);

        // when, then
        assertThat(adapter.providerSurelyCreatedNothing(TRANSACTION_ID)).isTrue();
    }

    @Test
    @DisplayName("given UNKNOWN with the flag, when asking after the retries, then the bank may have created it")
    void unknownRowMayBeCreated() {
        // given
        rowIs(ProviderCallStatus.UNKNOWN, true);

        // when, then
        assertThat(adapter.providerSurelyCreatedNothing(TRANSACTION_ID)).isFalse();
    }

    @Test
    @DisplayName("given a row left in CALLING, when asking after the retries, then the bank may have created it: the call never finished")
    void callingRowMayBeCreated() {
        // given
        rowIs(ProviderCallStatus.CALLING, false);

        // when, then
        assertThat(adapter.providerSurelyCreatedNothing(TRANSACTION_ID)).isFalse();
    }

    @Test
    @DisplayName("given no row, when asking after the retries, then nothing is decided as FAILED")
    void missingRowIsNotFailed() {
        // when, then
        assertThat(adapter.providerSurelyCreatedNothing(TRANSACTION_ID)).isFalse();
    }

    @Test
    @DisplayName("given the retries are over, when failing the deposit, then FAILED_UNAVAILABLE first, DepositFailed PROVIDER_UNAVAILABLE and its counter after")
    void failsDepositAsBankUnavailable() {
        // when
        adapter.failDepositAsBankUnavailable(deposit());

        // then
        InOrder order = inOrder(providerCallRepository, outcomeKafkaProducer);
        order.verify(providerCallRepository).markFailedAsUnavailable(TRANSACTION_ID);
        order.verify(outcomeKafkaProducer).sendAndAwaitAck(eq(EventTopics.DEPOSIT_FAILED), eq(TRANSACTION_ID),
                any(SpecificRecord.class));
        DepositFailed failed = (DepositFailed) publishedTo(EventTopics.DEPOSIT_FAILED);
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        verify(metrics).failedAsBankUnavailable(WebhookMetrics.DEPOSIT);
    }

    @Test
    @DisplayName("given the retries are over, when failing the withdrawal, then FAILED_UNAVAILABLE, WithdrawalFailed PROVIDER_UNAVAILABLE and its counter")
    void failsWithdrawalAsBankUnavailable() {
        // when
        adapter.failWithdrawalAsBankUnavailable(withdrawal());

        // then
        verify(providerCallRepository).markFailedAsUnavailable(TRANSACTION_ID);
        WithdrawalFailed failed = (WithdrawalFailed) publishedTo(EventTopics.WITHDRAWAL_FAILED);
        assertThat(failed.getFailureReason()).startsWith("PROVIDER_UNAVAILABLE");
        verify(metrics).failedAsBankUnavailable(WebhookMetrics.WITHDRAWAL);
    }

    @Test
    @DisplayName("given a SUCCESS transaction webhook, when applying it, then its ids go to provider_webhooks and DepositCompleted keyed by the transactionId")
    void successWebhookCompletesDeposit() {
        // given
        StatusUpdateDto update = webhook(StatusUpdateDto.StatusEnum.SUCCESS);

        // when
        adapter.applyTransactionOutcome(WEBHOOK_ID, update);

        // then
        verify(providerWebhookRepository).recordParsed(WEBHOOK_ID, TRANSACTION_ID, update.getId(), "SUCCESS");
        DepositCompleted completed = (DepositCompleted) publishedTo(EventTopics.DEPOSIT_COMPLETED);
        assertThat(completed.getTransactionId()).isEqualTo(TRANSACTION_ID);
        assertThat(completed.getUserId()).isEqualTo(USER_ID);
    }

    @Test
    @DisplayName("given a FAILED transaction webhook, when applying it, then DepositFailed")
    void failedWebhookFailsDeposit() {
        // when
        adapter.applyTransactionOutcome(WEBHOOK_ID, webhook(StatusUpdateDto.StatusEnum.FAILED));

        // then
        assertThat(publishedTo(EventTopics.DEPOSIT_FAILED)).isInstanceOf(DepositFailed.class);
    }

    @Test
    @DisplayName("given a SUCCESS payout webhook, when applying it, then WithdrawalCompleted")
    void successWebhookCompletesWithdrawal() {
        // when
        adapter.applyPayoutOutcome(WEBHOOK_ID, webhook(StatusUpdateDto.StatusEnum.SUCCESS));

        // then
        assertThat(publishedTo(EventTopics.WITHDRAWAL_COMPLETED)).isInstanceOf(WithdrawalCompleted.class);
    }

    @Test
    @DisplayName("given a FAILED payout webhook, when applying it, then its outcome goes to provider_webhooks and WithdrawalFailed")
    void failedWebhookFailsWithdrawal() {
        // given
        StatusUpdateDto update = webhook(StatusUpdateDto.StatusEnum.FAILED);

        // when
        adapter.applyPayoutOutcome(WEBHOOK_ID, update);

        // then
        verify(providerWebhookRepository).recordParsed(WEBHOOK_ID, TRANSACTION_ID, update.getId(), "FAILED");
        assertThat(publishedTo(EventTopics.WITHDRAWAL_FAILED)).isInstanceOf(WithdrawalFailed.class);
    }

    private void rowIs(ProviderCallStatus status, boolean providerMayHaveCreated) {
        ProviderCall call = mock(ProviderCall.class);
        lenient().when(call.getStatus()).thenReturn(status);
        lenient().when(call.isProviderMayHaveCreated()).thenReturn(providerMayHaveCreated);
        when(providerCallRepository.findById(TRANSACTION_ID)).thenReturn(Optional.of(call));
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
        return badRequest(null);
    }

    private static HttpClientErrorException badRequest(ErrorResponseDto body) {
        HttpClientErrorException refusal = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request",
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
        refusal.setBodyConvertFunction(type -> body);
        return refusal;
    }
}
