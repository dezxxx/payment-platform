package com.dezxxx.payment.unit.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.payment.adapter.FakePaymentProviderAdapter;
import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.metrics.PaymentMetrics;
import com.dezxxx.payment.provider.ProviderPaymentRequest;
import com.dezxxx.payment.provider.ProviderResult;
import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import com.dezxxx.provider.client.model.ErrorResponseDto;
import com.dezxxx.provider.client.model.PayoutDto;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.TransactionDto;
import com.dezxxx.provider.client.model.TransactionRequestDto;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

@ExtendWith(MockitoExtension.class)
@DisplayName("FakePaymentProviderAdapter: how a provider answer becomes accepted, rejected or unknown")
class FakePaymentProviderAdapterTest {

    private static final UUID TRANSACTION_UID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");
    private static final UUID EXTERNAL_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d92");
    private static final String NOTIFICATION_URL = "http://collector/api/v1/webhooks/fake-payment-provider";

    @Mock
    private TransactionsApi transactionsApi;

    @Mock
    private PayoutsApi payoutsApi;

    @Mock
    private PaymentMetrics metrics;

    private CircuitBreaker providerCircuitBreaker;

    private FakePaymentProviderAdapter adapter;

    @BeforeEach
    void setUp() {
        PaymentProperties properties = new PaymentProperties(
                new PaymentProperties.Provider("http://provider", "m_shop", "sk", Duration.ofSeconds(1),
                        Duration.ofSeconds(2), new PaymentProperties.Retry(2, Duration.ZERO)),
                new PaymentProperties.Notification(NOTIFICATION_URL),
                new PaymentProperties.Reconciliation(Duration.ofSeconds(5), 50, Duration.ofSeconds(10), Duration.ofMinutes(3),
                    Duration.ofMinutes(10), 4),
                new PaymentProperties.Kafka("payment.status.updated.payment-service.dlt", 3, Duration.ofSeconds(1)),
                new PaymentProperties.Metrics(Duration.ofSeconds(15)));
        // the same policy as the bean, with no pause between the attempts
        RetryTemplate retryTemplate = new RetryTemplate(RetryPolicy.builder()
                .includes(HttpServerErrorException.class, ResourceAccessException.class)
                .maxRetries(1)
                .delay(Duration.ZERO)
                .build());
        providerCircuitBreaker = CircuitBreaker.ofDefaults("provider");
        adapter = new FakePaymentProviderAdapter(transactionsApi, payoutsApi, providerCircuitBreaker, retryTemplate,
                properties, metrics);
    }

    @Test
    @DisplayName("given the provider answers 201, when creating a payment, then accepted with its id, and the request carries the key as transactionUid, the method and the deposit notification address")
    void createdPaymentIsAccepted() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenReturn(ResponseEntity.status(HttpStatus.CREATED)
                        .body(new TransactionDto().uid(EXTERNAL_ID)));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.accepted(EXTERNAL_ID));
        ArgumentCaptor<TransactionRequestDto> sent = ArgumentCaptor.forClass(TransactionRequestDto.class);
        verify(transactionsApi).createTransaction(sent.capture());
        assertThat(sent.getValue().getTransactionUid()).isEqualTo(TRANSACTION_UID.toString());
        assertThat(sent.getValue().getMethod()).isEqualTo(TransactionRequestDto.MethodEnum.CARD);
        assertThat(sent.getValue().getAmount()).isEqualByComparingTo("1010.00");
        assertThat(sent.getValue().getNotificationUrl()).isEqualTo(NOTIFICATION_URL);
        verify(metrics, never()).providerRetried();
    }

    @Test
    @DisplayName("given the provider answers 200 for a known transactionUid, when creating a payment, then accepted as well")
    void repeatedPaymentIsAccepted() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenReturn(ResponseEntity.ok(new TransactionDto().uid(EXTERNAL_ID)));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.accepted(EXTERNAL_ID));
    }

    @Test
    @DisplayName("given the provider answers 201 to a payout, when creating it, then accepted and the request went to payouts with the payout notification address")
    void createdPayoutIsAccepted() {
        // given
        when(payoutsApi.createPayout(any()))
                .thenReturn(ResponseEntity.status(HttpStatus.CREATED).body(new PayoutDto().uid(EXTERNAL_ID)));

        // when
        ProviderResult result = adapter.createPayout(payout());

        // then
        assertThat(result).isEqualTo(ProviderResult.accepted(EXTERNAL_ID));
        ArgumentCaptor<PayoutRequestDto> sent = ArgumentCaptor.forClass(PayoutRequestDto.class);
        verify(payoutsApi).createPayout(sent.capture());
        assertThat(sent.getValue().getTransactionUid()).isEqualTo(TRANSACTION_UID.toString());
        assertThat(sent.getValue().getNotificationUrl()).isEqualTo(NOTIFICATION_URL);
        verifyNoInteractions(transactionsApi);
    }

    @Test
    @DisplayName("given the provider answers 400, when creating a payment, then rejected after one call: a 4xx is never repeated")
    void badRequestIsRejected() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(clientError(HttpStatus.BAD_REQUEST,
                new ErrorResponseDto().error("LIMIT_EXCEEDED").message("Transfer limit for CARD is 10000.00")));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.rejected());
        verify(transactionsApi, times(1)).createTransaction(any());
    }

    @Test
    @DisplayName("given the provider answers 401, when creating a payment, then unreached: the provider did not look at the request, nothing was created")
    void unauthorizedIsUnreached() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(clientError(HttpStatus.UNAUTHORIZED, null));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unreached());
        verify(transactionsApi, times(1)).createTransaction(any());
    }

    @Test
    @DisplayName("given the provider answers 500 and then 401, when creating a payment, then unknown: the first call may have created the operation")
    void unauthorizedAfterServerErrorIsUnknown() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(HttpServerErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "error", HttpHeaders.EMPTY,
                        new byte[0], null))
                .thenThrow(clientError(HttpStatus.UNAUTHORIZED, null));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unknown());
        verify(transactionsApi, times(2)).createTransaction(any());
    }

    @Test
    @DisplayName("given the provider answers 400 IDEMPOTENCY_CONFLICT, when creating a payment, then unknown: the operation exists at the provider")
    void idempotencyConflictIsUnknown() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(clientError(HttpStatus.BAD_REQUEST,
                new ErrorResponseDto().error("IDEMPOTENCY_CONFLICT").message("transactionUid is used with other data")));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unknown());
    }

    @Test
    @DisplayName("given the provider answers 500 and then 201, when creating a payment, then accepted after two calls with the same transactionUid, one retry counted")
    void serverErrorThenCreatedIsAccepted() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(HttpServerErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error",
                        HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8))
                .thenReturn(ResponseEntity.status(HttpStatus.CREATED)
                        .body(new TransactionDto().uid(EXTERNAL_ID)));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.accepted(EXTERNAL_ID));
        ArgumentCaptor<TransactionRequestDto> sent = ArgumentCaptor.forClass(TransactionRequestDto.class);
        verify(transactionsApi, times(2)).createTransaction(sent.capture());
        assertThat(sent.getAllValues()).extracting(TransactionRequestDto::getTransactionUid)
                .containsOnly(TRANSACTION_UID.toString());
        verify(metrics, times(1)).providerRetried();
    }

    @Test
    @DisplayName("given the provider answers 500 every time, when creating a payment, then unknown after two calls")
    void serverErrorEveryTimeIsUnknown() {
        // given
        when(transactionsApi.createTransaction(any())).thenThrow(HttpServerErrorException.create(
                HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", HttpHeaders.EMPTY, new byte[0],
                StandardCharsets.UTF_8));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unknown());
        verify(transactionsApi, times(2)).createTransaction(any());
    }

    @Test
    @DisplayName("given the provider does not answer in time, when creating a payment, then unknown after two calls: a timeout is not a refusal")
    void timeoutIsUnknown() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unknown());
        verify(transactionsApi, times(2)).createTransaction(any());
    }

    @Test
    @DisplayName("given the provider answers with a body that cannot be read, when creating a payment, then unknown after one call: the request reached the provider")
    void unreadableAnswerIsUnknown() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new RestClientException("Error while extracting response"));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unknown());
        verify(transactionsApi, times(1)).createTransaction(any());
    }

    @Test
    @DisplayName("given the circuit breaker is open, when creating a payment, then unreached and the provider is not called")
    void openBreakerIsUnreached() {
        // given
        providerCircuitBreaker.transitionToOpenState();

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unreached());
        verifyNoInteractions(transactionsApi);
    }

    @Test
    @DisplayName("given the provider refuses the connection every time, when creating a payment, then unreached after two calls: the request was never sent")
    void connectionRefusedIsUnreached() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new ConnectException("Connection refused")));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unreached());
        verify(transactionsApi, times(2)).createTransaction(any());
    }

    @Test
    @DisplayName("given a read timeout and then a refused connection, when creating a payment, then unknown: the first request may have created the operation")
    void timeoutThenRefusedIsUnknown() {
        // given
        when(transactionsApi.createTransaction(any()))
                .thenThrow(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")))
                .thenThrow(new ResourceAccessException("I/O error", new ConnectException("Connection refused")));

        // when
        ProviderResult result = adapter.createPayment(deposit());

        // then
        assertThat(result).isEqualTo(ProviderResult.unknown());
    }

    private static ProviderPaymentRequest deposit() {
        return new ProviderPaymentRequest(TRANSACTION_UID, new BigDecimal("1010.00"), "UAH", "CARD");
    }

    private static ProviderPaymentRequest payout() {
        return new ProviderPaymentRequest(TRANSACTION_UID, new BigDecimal("500.00"), "UAH", null);
    }

    private static HttpClientErrorException clientError(HttpStatus status, ErrorResponseDto body) {
        HttpClientErrorException error = HttpClientErrorException.create(status, status.getReasonPhrase(),
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
        error.setBodyConvertFunction(type -> body);
        return error;
    }
}
