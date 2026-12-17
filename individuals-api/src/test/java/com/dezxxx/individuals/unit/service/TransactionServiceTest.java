package com.dezxxx.individuals.unit.service;

import static com.dezxxx.individuals.unit.service.ServiceTokens.USER_UID;
import static com.dezxxx.individuals.unit.service.ServiceTokens.accessToken;
import static com.dezxxx.individuals.unit.service.ServiceTokens.tokenWithoutUserUid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.individuals.api.model.DepositInitRequestDto;
import com.dezxxx.individuals.api.model.TransferInitUserRequestDto;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.gateway.currency.CurrencyRateServiceClient;
import com.dezxxx.individuals.gateway.payment.PaymentClient;
import com.dezxxx.individuals.gateway.payment.PaymentCreationResult;
import com.dezxxx.individuals.gateway.person.PersonClient;
import com.dezxxx.individuals.gateway.transaction.TransactionClient;
import com.dezxxx.individuals.gateway.transaction.TransactionSearch;
import com.dezxxx.individuals.mapper.TransactionMapper;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.individuals.service.TransactionService;
import com.dezxxx.payment.client.model.CreatePaymentRequestDto;
import com.dezxxx.payment.client.model.PaymentDto;
import com.dezxxx.payment.client.model.PaymentMethodDto;
import com.dezxxx.payment.client.model.PaymentStatusDto;
import com.dezxxx.payment.client.model.PaymentTypeDto;
import com.dezxxx.transaction.client.model.DepositConfirmRequestDto;
import com.dezxxx.transaction.client.model.PendingTransactionDto;
import com.dezxxx.transaction.client.model.ProviderPaymentResponseDto;
import com.dezxxx.transaction.client.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.client.model.TransactionInitResponseDto;
import com.dezxxx.transaction.client.model.TransactionStatusDto;
import com.dezxxx.transaction.client.model.TransactionStatusResponseDto;
import com.dezxxx.transaction.client.model.TransactionTypeDto;
import com.dezxxx.transaction.client.model.TransferConfirmRequestDto;
import com.dezxxx.transaction.client.model.TransferInitRequestDto;
import com.dezxxx.transaction.client.model.WalletResponseDto;
import com.dezxxx.transaction.client.model.WithdrawalConfirmRequestDto;
import com.dezxxx.transaction.client.model.WithdrawalInitRequestDto;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.util.context.Context;

@ExtendWith(MockitoExtension.class)
@DisplayName("TransactionService")
class TransactionServiceTest {

    private static final UUID WALLET_UID = UUID.fromString("3b0e6a0c-5f4e-4d1a-9a57-1c2b3d4e5f60");

    private static final UUID TARGET_WALLET_UID = UUID.fromString("9d8c7b6a-5f4e-4d3c-8b2a-1f0e9d8c7b6a");

    private static final String OFFER_TOKEN = "payload.signature";

    private static final UUID TRANSACTION_ID = UUID.fromString("7c9e6679-7425-40de-944b-e07fc1f90ae7");


    private static final UUID EXTERNAL_ID = UUID.fromString("1d2e3f4a-5b6c-4d7e-8f9a-0b1c2d3e4f5a");

    private static final UUID CARD = UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final String UKR = "UKR";

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    // the deposit amount with a 2.50 fee: what the provider charges and what the method limits are compared with
    private static final BigDecimal TOTAL = new BigDecimal("102.50");

    private static final BigDecimal CONVERSION_AMOUNT = new BigDecimal("150.00");

    private static final BigDecimal UAH_EUR = new BigDecimal("0.01994710");

    private static final BigDecimal UAH_USD = new BigDecimal("0.02198874");

    private static final BigDecimal USD_EUR = new BigDecimal("0.90715");

    @Mock
    private TransactionClient transactionClient;

    @Mock
    private CurrencyRateServiceClient currencyRateServiceClient;

    @Mock
    private PersonClient personClient;

    @Mock
    private PaymentClient paymentClient;

    @Spy
    private TransactionMapper transactionMapper;

    @Mock
    private AuthMetrics metrics;

    @InjectMocks
    private TransactionService transactionService;

    @Test
    @DisplayName("given the method fits the total, when initialising a deposit, then transaction-service gets the user's country and the terms reach the client")
    void initDepositWithCountry() {
        // given
        when(personClient.findCountry(USER_UID)).thenReturn(Mono.just(UKR));
        when(transactionClient.initDeposit(eq(USER_UID), any())).thenReturn(Mono.just(terms()));
        when(paymentClient.getPaymentMethods("UAH", UKR)).thenReturn(Mono.just(List.of(card("10.00", "5000.00"))));

        // when / then
        StepVerifier.create(transactionService.initDeposit(accessToken(), depositInit()))
                .assertNext(terms -> {
                    assertThat(terms.getOfferToken()).isEqualTo(OFFER_TOKEN);
                    assertThat(terms.getTotal()).isEqualByComparingTo(TOTAL);
                })
                .verifyComplete();
        ArgumentCaptor<com.dezxxx.transaction.client.model.DepositInitRequestDto> sent =
                ArgumentCaptor.forClass(com.dezxxx.transaction.client.model.DepositInitRequestDto.class);
        verify(transactionClient).initDeposit(eq(USER_UID), sent.capture());
        assertThat(sent.getValue().getCountry()).isEqualTo(UKR);
        assertThat(sent.getValue().getPaymentMethodId()).isEqualTo(CARD);
    }

    @Test
    @DisplayName("given the amount fits the method but the total with the fee does not, when initialising a deposit, then 409 PAYMENT_METHOD_NOT_APPLICABLE")
    void totalWithFeeOverTheLimit() {
        // given
        when(personClient.findCountry(USER_UID)).thenReturn(Mono.just(UKR));
        when(transactionClient.initDeposit(eq(USER_UID), any())).thenReturn(Mono.just(terms()));
        when(paymentClient.getPaymentMethods("UAH", UKR)).thenReturn(Mono.just(List.of(card("10.00", "101.00"))));

        // when / then
        StepVerifier.create(transactionService.initDeposit(accessToken(), depositInit()))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE))
                .verify();
    }

    @Test
    @DisplayName("given the chosen method is not among the user's, when initialising a deposit, then 409 PAYMENT_METHOD_NOT_APPLICABLE")
    void methodNotInTheList() {
        // given
        when(personClient.findCountry(USER_UID)).thenReturn(Mono.just(UKR));
        when(transactionClient.initDeposit(eq(USER_UID), any())).thenReturn(Mono.just(terms()));
        when(paymentClient.getPaymentMethods("UAH", UKR)).thenReturn(Mono.just(List.of()));

        // when / then
        StepVerifier.create(transactionService.initDeposit(accessToken(), depositInit()))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE))
                .verify();
    }

    @Test
    @DisplayName("given the payment is created, when confirming a deposit, then PENDING, the provider's id kept, and payment-service got the transaction id, the total, the method and the country from the confirm answer")
    void depositPaymentCreated() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(created()));
        givenProviderPaymentKept();

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.PENDING))
                .verifyComplete();
        CreatePaymentRequestDto sent = sentPayment();
        assertThat(sent.getTransactionUid()).isEqualTo(TRANSACTION_ID);
        assertThat(sent.getUserUid()).isEqualTo(USER_UID);
        assertThat(sent.getType()).isEqualTo(PaymentTypeDto.DEPOSIT);
        assertThat(sent.getAmount()).isEqualByComparingTo(TOTAL);
        assertThat(sent.getCurrencyCode()).isEqualTo("UAH");
        assertThat(sent.getPaymentMethodId()).isEqualTo(CARD);
        assertThat(sent.getCountry()).isEqualTo(UKR);
        verify(transactionClient).setProviderPayment(USER_UID, TRANSACTION_ID, EXTERNAL_ID);
        verify(transactionClient, never()).cancelTransaction(any(), any());
    }

    @Test
    @DisplayName("given the provider's id is not kept (transaction-service fails), when confirming a deposit, then still PENDING: only a WARN, the outcome event fills it")
    void providerPaymentNotKeptStillPending() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(created()));
        when(transactionClient.setProviderPayment(USER_UID, TRANSACTION_ID, EXTERNAL_ID))
                .thenReturn(Mono.error(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE)));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.PENDING))
                .verifyComplete();
        verify(transactionClient, never()).cancelTransaction(any(), any());
    }

    @Test
    @DisplayName("given transaction-service keeps another provider id, when confirming a deposit, then still PENDING: the mismatch is only logged")
    void providerPaymentMismatchStillPending() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(created()));
        when(transactionClient.setProviderPayment(USER_UID, TRANSACTION_ID, EXTERNAL_ID))
                .thenReturn(Mono.error(new ApiException(ErrorCode.PROVIDER_PAYMENT_MISMATCH)));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.PENDING))
                .verifyComplete();
        verify(transactionClient, never()).cancelTransaction(any(), any());
    }

    @Test
    @DisplayName("given the payment outcome is unknown (202, 5xx, no answer), when confirming a deposit, then PENDING and nothing is cancelled")
    void outcomeUnknownStaysPending() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(PaymentCreationResult.outcomeUnknown()));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.PENDING))
                .verifyComplete();
        verify(transactionClient, never()).cancelTransaction(any(), any());
        verify(transactionClient, never()).setProviderPayment(any(), any(), any());
    }

    @Test
    @DisplayName("given payment-service refuses for sure, when confirming a deposit, then the transaction is cancelled once and comes back FAILED")
    void paymentNotCreatedCancels() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(PaymentCreationResult.refused()));
        when(transactionClient.cancelTransaction(USER_UID, TRANSACTION_ID))
                .thenReturn(Mono.just(confirmed(TransactionStatusDto.FAILED)));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.FAILED))
                .verifyComplete();
        verify(transactionClient, times(1)).cancelTransaction(USER_UID, TRANSACTION_ID);
        verify(metrics).compensationDone();
    }

    @Test
    @DisplayName("given the payment is already SUCCESS, when confirm is repeated, then the transaction is completed with the provider's id")
    void paidPaymentCompletes() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(payment(PaymentStatusDto.SUCCESS)));
        when(transactionClient.completeTransaction(USER_UID, TRANSACTION_ID, EXTERNAL_ID))
                .thenReturn(Mono.just(confirmed(TransactionStatusDto.COMPLETED)));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.COMPLETED))
                .verifyComplete();
    }

    @Test
    @DisplayName("given two PENDING transactions and the first cannot be cancelled, when recovering, then the second is still completed and no error leaves")
    void recoveryGoesOnAfterFailure() {
        // given
        UUID otherUser = UUID.randomUUID();
        UUID otherTransaction = UUID.randomUUID();
        when(transactionClient.claimPendingTransactions()).thenReturn(Mono.just(List.of(
                new PendingTransactionDto(USER_UID, TransactionTypeDto.DEPOSIT, confirmedDeposit()),
                new PendingTransactionDto(otherUser, TransactionTypeDto.WITHDRAWAL,
                        new TransactionConfirmResponseDto().transactionId(otherTransaction)
                                .status(TransactionStatusDto.PENDING)))));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(PaymentCreationResult.refused()),
                Mono.just(payment(PaymentStatusDto.SUCCESS)));
        when(transactionClient.cancelTransaction(USER_UID, TRANSACTION_ID))
                .thenReturn(Mono.error(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE)));
        when(transactionClient.completeTransaction(otherUser, otherTransaction, EXTERNAL_ID))
                .thenReturn(Mono.just(new TransactionConfirmResponseDto().transactionId(otherTransaction)
                        .status(TransactionStatusDto.COMPLETED)));

        // when / then
        StepVerifier.create(transactionService.recoverPendingPayments()).verifyComplete();
        verify(transactionClient).completeTransaction(otherUser, otherTransaction, EXTERNAL_ID);
        verify(metrics).compensationFailed();
    }

    @Test
    @DisplayName("given the outcome came before the cancel, when the cancel answers TRANSACTION_NOT_CANCELLABLE, then the transaction is read and returned as it is")
    void outcomeBeforeCancel() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(PaymentCreationResult.refused()));
        when(transactionClient.cancelTransaction(USER_UID, TRANSACTION_ID))
                .thenReturn(Mono.error(new ApiException(ErrorCode.TRANSACTION_NOT_CANCELLABLE)));
        when(transactionClient.getTransactionStatus(USER_UID, TRANSACTION_ID)).thenReturn(Mono.just(status()));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.COMPLETED))
                .verifyComplete();
        verify(metrics, never()).compensationFailed();
    }

    @Test
    @DisplayName("given the cancel fails too, when confirming a deposit, then 503 PAYMENT_NOT_COMPENSATED and the failure is counted")
    void cancelFails() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(PaymentCreationResult.refused()));
        when(transactionClient.cancelTransaction(USER_UID, TRANSACTION_ID))
                .thenReturn(Mono.error(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE)));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PAYMENT_NOT_COMPENSATED))
                .verify();
        verify(metrics).compensationFailed();
        verify(transactionClient, times(1)).cancelTransaction(USER_UID, TRANSACTION_ID);
    }

    @Test
    @DisplayName("given a repeated confirm of a finished transaction, when confirming a deposit, then it is returned and payment-service is not called")
    void finishedTransactionReturnedAsIs() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmDeposit(USER_UID, request))
                .thenReturn(Mono.just(confirmedDeposit().status(TransactionStatusDto.COMPLETED)));

        // when / then
        StepVerifier.create(transactionService.confirmDeposit(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.COMPLETED))
                .verifyComplete();
        verifyNoInteractions(paymentClient);
    }

    @Test
    @DisplayName("given the client leaves while the transaction is being confirmed, when transaction-service answers, then the payment is still created and its provider id kept")
    void clientLeavesDuringConfirmPaymentStillCreated() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        Sinks.One<TransactionConfirmResponseDto> confirmAnswer = Sinks.one();
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(confirmAnswer.asMono());
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(created()));
        givenProviderPaymentKept();

        // when
        transactionService.confirmDeposit(accessToken(), request).subscribe().dispose();
        confirmAnswer.tryEmitValue(confirmedDeposit()).orThrow();

        // then
        verify(transactionClient).setProviderPayment(USER_UID, TRANSACTION_ID, EXTERNAL_ID);
    }

    @Test
    @DisplayName("given the client leaves while the payment is being created, when the payment is refused, then the transaction is still cancelled in the request's context")
    void clientLeavesDuringPaymentStillCancelled() {
        // given
        DepositConfirmRequestDto request = new DepositConfirmRequestDto(OFFER_TOKEN);
        Sinks.One<PaymentCreationResult> paymentAnswer = Sinks.one();
        AtomicReference<String> traceOfCancel = new AtomicReference<>();
        when(transactionClient.confirmDeposit(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(paymentAnswer.asMono());
        when(transactionClient.cancelTransaction(USER_UID, TRANSACTION_ID)).thenReturn(Mono.deferContextual(context -> {
            traceOfCancel.set(context.get("trace"));
            return Mono.just(confirmed(TransactionStatusDto.FAILED));
        }));

        // when
        transactionService.confirmDeposit(accessToken(), request)
                .contextWrite(Context.of("trace", "request-trace"))
                .subscribe()
                .dispose();
        paymentAnswer.tryEmitValue(PaymentCreationResult.refused()).orThrow();

        // then
        verify(metrics).compensationDone();
        assertThat(traceOfCancel.get()).isEqualTo("request-trace");
    }

    @Test
    @DisplayName("given the client leaves while the transaction is being cancelled, when transaction-service answers, then the cancel is finished")
    void clientLeavesDuringCancelStillCancelled() {
        // given
        WithdrawalConfirmRequestDto request = new WithdrawalConfirmRequestDto(OFFER_TOKEN);
        Sinks.One<TransactionConfirmResponseDto> cancelAnswer = Sinks.one();
        when(transactionClient.confirmWithdrawal(USER_UID, request)).thenReturn(Mono.just(confirmedDeposit()));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(PaymentCreationResult.refused()));
        when(transactionClient.cancelTransaction(USER_UID, TRANSACTION_ID)).thenReturn(cancelAnswer.asMono());

        // when
        transactionService.confirmWithdrawal(accessToken(), request).subscribe().dispose();
        cancelAnswer.tryEmitValue(confirmed(TransactionStatusDto.FAILED)).orThrow();

        // then
        verify(metrics).compensationDone();
    }

    @Test
    @DisplayName("given a withdrawal, when confirming it, then the payout goes to payment-service as WITHDRAWAL without a method or a country")
    void withdrawalPaymentHasNoMethod() {
        // given
        WithdrawalConfirmRequestDto request = new WithdrawalConfirmRequestDto(OFFER_TOKEN);
        TransactionConfirmResponseDto confirmedWithdrawal = confirmed(TransactionStatusDto.PENDING)
                .amount(AMOUNT)
                .currencyCode("UAH");
        when(transactionClient.confirmWithdrawal(USER_UID, request)).thenReturn(Mono.just(confirmedWithdrawal));
        when(paymentClient.createPayment(any())).thenReturn(Mono.just(created()));
        givenProviderPaymentKept();

        // when / then
        StepVerifier.create(transactionService.confirmWithdrawal(accessToken(), request))
                .assertNext(confirmed -> assertThat(confirmed.getStatus()).isEqualTo(TransactionStatusDto.PENDING))
                .verifyComplete();
        CreatePaymentRequestDto sent = sentPayment();
        assertThat(sent.getType()).isEqualTo(PaymentTypeDto.WITHDRAWAL);
        assertThat(sent.getAmount()).isEqualByComparingTo(AMOUNT);
        assertThat(sent.getPaymentMethodId()).isNull();
        assertThat(sent.getCountry()).isNull();
    }

    @Test
    @DisplayName("given a token, when initialising a withdrawal, then the terms come for the token's user_uid")
    void initWithdrawalForTokenUser() {
        // given
        WithdrawalInitRequestDto request = new WithdrawalInitRequestDto(WALLET_UID, AMOUNT);
        when(transactionClient.initWithdrawal(USER_UID, request)).thenReturn(Mono.just(terms()));

        // when / then
        StepVerifier.create(transactionService.initWithdrawal(accessToken(), request))
                .expectNextCount(1)
                .verifyComplete();
    }

    @Test
    @DisplayName("given two wallets of one currency, when initialising a transfer, then no rates are asked and none are sent")
    void initTransferInOneCurrency() {
        // given
        when(transactionClient.getWalletsByUserUid(USER_UID))
                .thenReturn(Mono.just(List.of(wallet(WALLET_UID, "USD"), wallet(TARGET_WALLET_UID, "USD"))));
        when(transactionClient.initTransfer(eq(USER_UID), any())).thenReturn(Mono.just(terms()));

        // when / then
        StepVerifier.create(transactionService.initTransfer(accessToken(), transferRequest()))
                .expectNextCount(1)
                .verifyComplete();

        // then
        TransferInitRequestDto sent = sentTransfer();
        assertThat(sent.getWalletUid()).isEqualTo(WALLET_UID);
        assertThat(sent.getTargetWalletUid()).isEqualTo(TARGET_WALLET_UID);
        assertThat(sent.getAmount()).isEqualByComparingTo(CONVERSION_AMOUNT);
        assertThat(sent.getSourceCode()).isNull();
        assertThat(sent.getRate()).isNull();
        assertThat(sent.getRateToUsd()).isNull();
        verifyNoInteractions(currencyRateServiceClient);
    }

    @Test
    @DisplayName("given a target wallet not among the user's, when initialising a transfer, then transaction-service gets it without rates")
    void initTransferWithForeignWallet() {
        // given
        when(transactionClient.getWalletsByUserUid(USER_UID)).thenReturn(Mono.just(List.of(wallet(WALLET_UID, "UAH"))));
        when(transactionClient.initTransfer(eq(USER_UID), any()))
                .thenReturn(Mono.error(new ApiException(ErrorCode.WALLET_NOT_FOUND)));

        // when / then
        StepVerifier.create(transactionService.initTransfer(accessToken(), transferRequest()))
                .expectErrorSatisfies(error ->
                        assertThat(((ApiException) error).getErrorCode()).isEqualTo(ErrorCode.WALLET_NOT_FOUND))
                .verify();

        // then
        assertThat(sentTransfer().getRate()).isNull();
        verifyNoInteractions(currencyRateServiceClient);
    }

    @Test
    @DisplayName("given UAH -> EUR, when initialising a transfer, then the pair rate and the UAH -> USD rate go to transaction-service")
    void initTransferBetweenCurrencies() {
        // given
        when(transactionClient.getWalletsByUserUid(USER_UID))
                .thenReturn(Mono.just(List.of(wallet(WALLET_UID, "UAH"), wallet(TARGET_WALLET_UID, "EUR"))));
        when(currencyRateServiceClient.getRate("UAH", "EUR")).thenReturn(Mono.just(UAH_EUR));
        when(currencyRateServiceClient.getRate("UAH", "USD")).thenReturn(Mono.just(UAH_USD));
        when(transactionClient.initTransfer(eq(USER_UID), any())).thenReturn(Mono.just(terms()));

        // when / then
        StepVerifier.create(transactionService.initTransfer(accessToken(), transferRequest()))
                .expectNextCount(1)
                .verifyComplete();

        // then
        TransferInitRequestDto sent = sentTransfer();
        assertThat(sent.getSourceCode()).isEqualTo("UAH");
        assertThat(sent.getDestinationCode()).isEqualTo("EUR");
        assertThat(sent.getRate()).isEqualByComparingTo(UAH_EUR);
        assertThat(sent.getRateToUsd()).isEqualByComparingTo(UAH_USD);
        assertThat(sent.getAmount()).isEqualByComparingTo(CONVERSION_AMOUNT);
    }

    @Test
    @DisplayName("given USD -> EUR, when initialising a transfer, then one rate call and rateToUsd is 1")
    void initTransferFromUsd() {
        // given
        when(transactionClient.getWalletsByUserUid(USER_UID))
                .thenReturn(Mono.just(List.of(wallet(WALLET_UID, "USD"), wallet(TARGET_WALLET_UID, "EUR"))));
        when(currencyRateServiceClient.getRate("USD", "EUR")).thenReturn(Mono.just(USD_EUR));
        when(transactionClient.initTransfer(eq(USER_UID), any())).thenReturn(Mono.just(terms()));

        // when / then
        StepVerifier.create(transactionService.initTransfer(accessToken(), transferRequest()))
                .expectNextCount(1)
                .verifyComplete();

        // then
        TransferInitRequestDto sent = sentTransfer();
        assertThat(sent.getRate()).isEqualByComparingTo(USD_EUR);
        assertThat(sent.getRateToUsd()).isEqualByComparingTo(BigDecimal.ONE);
        verify(currencyRateServiceClient).getRate("USD", "EUR");
        verifyNoMoreInteractions(currencyRateServiceClient);
    }

    @Test
    @DisplayName("given UAH -> USD, when initialising a transfer, then the same rate is asked twice and goes as rate and rateToUsd")
    void initTransferToUsd() {
        // given
        when(transactionClient.getWalletsByUserUid(USER_UID))
                .thenReturn(Mono.just(List.of(wallet(WALLET_UID, "UAH"), wallet(TARGET_WALLET_UID, "USD"))));
        when(currencyRateServiceClient.getRate("UAH", "USD")).thenReturn(Mono.just(UAH_USD));
        when(transactionClient.initTransfer(eq(USER_UID), any())).thenReturn(Mono.just(terms()));

        // when / then
        StepVerifier.create(transactionService.initTransfer(accessToken(), transferRequest()))
                .expectNextCount(1)
                .verifyComplete();

        // then
        TransferInitRequestDto sent = sentTransfer();
        assertThat(sent.getRate()).isEqualByComparingTo(UAH_USD);
        assertThat(sent.getRateToUsd()).isEqualByComparingTo(UAH_USD);
        verify(currencyRateServiceClient, times(2)).getRate("UAH", "USD");
        verifyNoMoreInteractions(currencyRateServiceClient);
    }

    @Test
    @DisplayName("given no valid rate, when initialising a transfer, then RATE_NOT_FOUND and transaction-service is not asked for terms")
    void initTransferWithoutRate() {
        // given
        when(transactionClient.getWalletsByUserUid(USER_UID))
                .thenReturn(Mono.just(List.of(wallet(WALLET_UID, "UAH"), wallet(TARGET_WALLET_UID, "EUR"))));
        when(currencyRateServiceClient.getRate("UAH", "EUR"))
                .thenReturn(Mono.error(new ApiException(ErrorCode.RATE_NOT_FOUND)));
        when(currencyRateServiceClient.getRate("UAH", "USD")).thenReturn(Mono.just(UAH_USD));

        // when / then
        StepVerifier.create(transactionService.initTransfer(accessToken(), transferRequest()))
                .expectErrorSatisfies(error ->
                        assertThat(((ApiException) error).getErrorCode()).isEqualTo(ErrorCode.RATE_NOT_FOUND))
                .verify();

        // then
        verify(transactionClient, never()).initTransfer(any(), any());
    }

    @Test
    @DisplayName("given a token without user_uid, when initialising a transfer, then INTERNAL_ERROR and nobody is called")
    void initTransferWithoutUserUid() {
        // when / then
        StepVerifier.create(transactionService.initTransfer(tokenWithoutUserUid(), transferRequest()))
                .expectErrorSatisfies(error ->
                        assertThat(((ApiException) error).getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR))
                .verify();

        // then
        verifyNoInteractions(transactionClient, currencyRateServiceClient);
    }

    @Test
    @DisplayName("given a token, when confirming a transfer, then the transaction is confirmed for the token's user_uid")
    void confirmTransferForTokenUser() {
        // given
        TransferConfirmRequestDto request = new TransferConfirmRequestDto(OFFER_TOKEN);
        when(transactionClient.confirmTransfer(USER_UID, request)).thenReturn(Mono.just(confirmed()));

        // when / then
        StepVerifier.create(transactionService.confirmTransfer(accessToken(), request))
                .expectNextCount(1)
                .verifyComplete();
    }

    @Test
    @DisplayName("given a token, when reading a status, then the transaction is looked up among the token user's")
    void statusForTokenUser() {
        // given
        when(transactionClient.getTransactionStatus(USER_UID, TRANSACTION_ID)).thenReturn(Mono.just(status()));

        // when / then
        StepVerifier.create(transactionService.getTransactionStatus(accessToken(), TRANSACTION_ID))
                .assertNext(status -> assertThat(status.getStatus()).isEqualTo(TransactionStatusDto.COMPLETED))
                .verifyComplete();
    }

    @Test
    @DisplayName("given a token, when searching, then the filters go with the token's user_uid")
    void searchForTokenUser() {
        // given
        TransactionSearch search = new TransactionSearch(WALLET_UID, TransactionTypeDto.DEPOSIT, null, null, null, 0, 20);
        when(transactionClient.searchTransactions(USER_UID, search)).thenReturn(Mono.just(List.of(status())));

        // when / then
        StepVerifier.create(transactionService.searchTransactions(accessToken(), search))
                .assertNext(transactions -> assertThat(transactions).hasSize(1))
                .verifyComplete();
    }

    @Test
    @DisplayName("given a token without user_uid, when confirming, then INTERNAL_ERROR and transaction-service is not called")
    void refusesTokenWithoutUserUid() {
        // given
        WithdrawalConfirmRequestDto request = new WithdrawalConfirmRequestDto(OFFER_TOKEN);

        // when / then
        StepVerifier.create(transactionService.confirmWithdrawal(tokenWithoutUserUid(), request))
                .expectErrorSatisfies(error ->
                        assertThat(((ApiException) error).getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR))
                .verify();

        // then
        verifyNoInteractions(transactionClient);
    }

    private TransferInitRequestDto sentTransfer() {
        ArgumentCaptor<TransferInitRequestDto> sent = ArgumentCaptor.forClass(TransferInitRequestDto.class);
        verify(transactionClient).initTransfer(eq(USER_UID), sent.capture());
        return sent.getValue();
    }

    private static TransferInitUserRequestDto transferRequest() {
        return new TransferInitUserRequestDto(WALLET_UID, TARGET_WALLET_UID, CONVERSION_AMOUNT);
    }

    private static WalletResponseDto wallet(UUID uid, String currencyCode) {
        return new WalletResponseDto(uid, currencyCode + " wallet", UUID.randomUUID(), currencyCode, "ACTIVE",
                new BigDecimal("200.00"));
    }

    private static TransactionInitResponseDto terms() {
        return new TransactionInitResponseDto()
                .amount(AMOUNT)
                .fee(new BigDecimal("2.50"))
                .total(TOTAL)
                .currencyCode("UAH")
                .expiresAt(OffsetDateTime.parse("2026-10-29T12:05:00Z"))
                .offerToken(OFFER_TOKEN);
    }

    private static DepositInitRequestDto depositInit() {
        return new DepositInitRequestDto().walletUid(WALLET_UID).amount(AMOUNT).paymentMethodId(CARD);
    }

    private static PaymentMethodDto card(String minAmount, String maxAmount) {
        return new PaymentMethodDto()
                .uid(CARD)
                .code("CARD")
                .name("Bank card")
                .currencyCode("UAH")
                .minAmount(new BigDecimal(minAmount))
                .maxAmount(new BigDecimal(maxAmount));
    }

    private static TransactionConfirmResponseDto confirmed() {
        return confirmed(TransactionStatusDto.PENDING);
    }

    private static TransactionConfirmResponseDto confirmed(TransactionStatusDto status) {
        return new TransactionConfirmResponseDto().transactionId(TRANSACTION_ID).status(status);
    }

    // the confirm answer of a deposit: the id and the total the provider charges, the method and the country
    private static TransactionConfirmResponseDto confirmedDeposit() {
        return confirmed(TransactionStatusDto.PENDING)
                .amount(TOTAL)
                .currencyCode("UAH")
                .paymentMethodId(CARD)
                .country(UKR);
    }

    private static PaymentCreationResult created() {
        return payment(PaymentStatusDto.PENDING);
    }

    private static PaymentCreationResult payment(PaymentStatusDto status) {
        return PaymentCreationResult.created(new PaymentDto().paymentId(UUID.randomUUID()).transactionUid(TRANSACTION_ID)
                .status(status).externalId(EXTERNAL_ID));
    }

    private void givenProviderPaymentKept() {
        when(transactionClient.setProviderPayment(USER_UID, TRANSACTION_ID, EXTERNAL_ID))
                .thenReturn(Mono.just(new ProviderPaymentResponseDto().transactionId(TRANSACTION_ID)
                        .externalId(EXTERNAL_ID)));
    }

    private CreatePaymentRequestDto sentPayment() {
        ArgumentCaptor<CreatePaymentRequestDto> sent = ArgumentCaptor.forClass(CreatePaymentRequestDto.class);
        verify(paymentClient).createPayment(sent.capture());
        return sent.getValue();
    }
    private static TransactionStatusResponseDto status() {
        return new TransactionStatusResponseDto(TRANSACTION_ID, TransactionTypeDto.DEPOSIT, TransactionStatusDto.COMPLETED,
                WALLET_UID, AMOUNT, OffsetDateTime.parse("2026-10-26T12:00:00Z"));
    }
}
