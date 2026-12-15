package com.dezxxx.transaction.unit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.api.model.TransactionStatusDto;
import com.dezxxx.transaction.config.FeeProperties;
import com.dezxxx.transaction.config.OfferTokenProperties;
import com.dezxxx.transaction.config.TransferProperties;
import com.dezxxx.transaction.entity.outbox.OutboxEventEntity;
import com.dezxxx.transaction.entity.transaction.TransactionEntity;
import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.exception.ErrorCode;
import com.dezxxx.transaction.exception.TransactionServiceException;
import com.dezxxx.transaction.mapper.TransactionMapper;
import com.dezxxx.transaction.metrics.TransactionMetrics;
import com.dezxxx.transaction.repository.OutboxEventRepository;
import com.dezxxx.transaction.repository.PendingTransactionRepository;
import com.dezxxx.transaction.repository.TransactionRepository;
import com.dezxxx.transaction.service.TransactionService;
import com.dezxxx.transaction.service.WalletService;
import com.dezxxx.transaction.token.OfferTokenSigner;
import com.dezxxx.transaction.validation.DateRangeValidator;
import com.dezxxx.transaction.validation.OfferTokenValidator;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("TransactionService: finishing by the payment outcome and by the cancel")
class TransactionServiceFinalizeTest {

    private static final UUID USER_UID = UUID.fromString("6f1d2a4e-8c3b-4a7f-9e2d-1b5c7a9f0e33");

    private static final UUID WALLET_UID = UUID.fromString("3b2f9c1a-5d4e-4f6a-8b7c-9d0e1f2a3b4c");

    private static final UUID TRANSACTION_UID = UUID.fromString("9c8b7a6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d");

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    private static final BigDecimal FEE = new BigDecimal("1.00");


    private static final UUID EXTERNAL_ID = UUID.fromString("1d2e3f4a-5b6c-4d7e-8f9a-0b1c2d3e4f5a");

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private WalletService walletService;

    @Mock
    private TransactionMapper transactionMapper;

    @Mock
    private DateRangeValidator dateRangeValidator;

    @Mock
    private Tracer tracer;

    @Mock
    private Propagator propagator;

    @Mock
    private OfferTokenSigner offerTokenSigner;

    @Mock
    private OfferTokenValidator offerTokenValidator;

    @Mock
    private TransactionMetrics transactionMetrics;

    @Mock
    private PendingTransactionRepository pendingTransactionRepository;

    @Mock
    private OutboxEventRepository outboxEventRepository;

    private TransactionService transactionService;

    @BeforeEach
    void setUp() {
        transactionService = new TransactionService(transactionRepository, pendingTransactionRepository, outboxEventRepository,
                JsonMapper.builder().build(),
                walletService,
                new FeeProperties(BigDecimal.ZERO, new BigDecimal("0.01"), new BigDecimal("0.005")),
                new TransferProperties(new BigDecimal("1.00")), transactionMapper, dateRangeValidator, tracer, propagator, offerTokenSigner, offerTokenValidator,
                new OfferTokenProperties("secret", Duration.ofMinutes(5)), transactionMetrics, Clock.systemUTC());
    }

    @Test
    @DisplayName("given a PENDING deposit, when its payment succeeds, then COMPLETED, the amount credited and counted")
    void completedDepositCredits() {
        // given
        givenFound(transaction(TransactionPaymentType.DEPOSIT, FEE));
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.COMPLETED, null, 1);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null, null);

        // then
        verify(walletService).credit(WALLET_UID, USER_UID, AMOUNT);
        verify(transactionMetrics).finishedAfterCommit(TransactionPaymentType.DEPOSIT, TransactionStatus.COMPLETED);
    }

    @Test
    @DisplayName("given a PENDING deposit, when its payment fails, then FAILED with the reason, no money moves, counted")
    void failedDepositMovesNothing() {
        // given
        givenFound(transaction(TransactionPaymentType.DEPOSIT, FEE));
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.FAILED, "Bank refused", 1);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.FAILED, "Bank refused", null);

        // then
        verifyNoInteractions(walletService);
        verify(transactionMetrics).finishedAfterCommit(TransactionPaymentType.DEPOSIT, TransactionStatus.FAILED);
    }

    @Test
    @DisplayName("given a PENDING withdrawal with a 1.00 fee, when its payout fails, then 101.00 goes back to the wallet")
    void failedWithdrawalReturnsAmountAndFee() {
        // given
        givenFound(transaction(TransactionPaymentType.WITHDRAWAL, FEE));
        givenFinished(TransactionPaymentType.WITHDRAWAL, TransactionStatus.FAILED, "Bank refused", 1);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.FAILED, "Bank refused", null);

        // then
        verify(walletService).credit(WALLET_UID, USER_UID, new BigDecimal("101.00"));
        verify(transactionMetrics).finishedAfterCommit(TransactionPaymentType.WITHDRAWAL, TransactionStatus.FAILED);
    }

    @Test
    @DisplayName("given a PENDING withdrawal, when its payout succeeds, then no money moves: it was debited on confirm")
    void completedWithdrawalMovesNothing() {
        // given
        givenFound(transaction(TransactionPaymentType.WITHDRAWAL, FEE));
        givenFinished(TransactionPaymentType.WITHDRAWAL, TransactionStatus.COMPLETED, null, 1);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null, null);

        // then
        verifyNoInteractions(walletService);
        verify(transactionMetrics).finishedAfterCommit(TransactionPaymentType.WITHDRAWAL,
                TransactionStatus.COMPLETED);
    }

    @Test
    @DisplayName("given an already completed deposit, when the same outcome comes again, then nothing changes and nothing is counted")
    void repeatedOutcomeChangesNothing() {
        // given
        givenFound(transaction(TransactionPaymentType.DEPOSIT, FEE));
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.COMPLETED, null, 0);
        givenStatusNow(TransactionStatus.COMPLETED);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null, null);

        // then
        verifyNoInteractions(walletService);
        verifyNoInteractions(transactionMetrics);
    }

    @Test
    @DisplayName("given a withdrawal cancelled and refunded, when its payout succeeds after all, then the balance stays and the inconsistency is counted")
    void successAfterCancelIsInconsistent() {
        // given
        givenFound(transaction(TransactionPaymentType.WITHDRAWAL, FEE));
        givenFinished(TransactionPaymentType.WITHDRAWAL, TransactionStatus.COMPLETED, null, 0);
        givenStatusNow(TransactionStatus.FAILED);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null, null);

        // then
        verifyNoInteractions(walletService);
        verify(transactionMetrics).inconsistent(TransactionPaymentType.WITHDRAWAL);
        verify(transactionMetrics, never()).finishedAfterCommit(any(), any());
    }

    @Test
    @DisplayName("given an unknown transaction, when its outcome comes, then TRANSACTION_NOT_FOUND, which the error handler sends to the DLT")
    void unknownTransactionThrows() {
        // given
        when(transactionRepository.findById(TRANSACTION_UID)).thenReturn(Optional.empty());

        // when / then
        assertThatThrownBy(() -> transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null, null))
                .isInstanceOfSatisfying(TransactionServiceException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TRANSACTION_NOT_FOUND));
        verifyNoInteractions(walletService);
        verifyNoInteractions(transactionMetrics);
    }

    @Test
    @DisplayName("given a PENDING withdrawal with a 1.00 fee, when it is cancelled, then FAILED, reason CANCELLED, 101.00 back to the wallet")
    void cancelledWithdrawalRefunds() {
        // given
        givenOwn(transaction(TransactionPaymentType.WITHDRAWAL, FEE));
        givenFinished(TransactionPaymentType.WITHDRAWAL, TransactionStatus.FAILED, "CANCELLED", 1);
        when(transactionMapper.toConfirmResponse(TRANSACTION_UID, TransactionStatus.FAILED))
                .thenReturn(new TransactionConfirmResponseDto().transactionId(TRANSACTION_UID)
                        .status(TransactionStatusDto.FAILED));

        // when
        TransactionConfirmResponseDto cancelled = transactionService.cancelTransaction(USER_UID, TRANSACTION_UID);

        // then
        assertThat(cancelled.getStatus()).isEqualTo(TransactionStatusDto.FAILED);
        verify(walletService).credit(WALLET_UID, USER_UID, new BigDecimal("101.00"));
        verify(transactionMetrics).finishedAfterCommit(TransactionPaymentType.WITHDRAWAL, TransactionStatus.FAILED);
    }

    @Test
    @DisplayName("given a PENDING deposit, when it is cancelled, then FAILED and no money moves")
    void cancelledDepositMovesNothing() {
        // given
        givenOwn(transaction(TransactionPaymentType.DEPOSIT, FEE));
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.FAILED, "CANCELLED", 1);

        // when
        transactionService.cancelTransaction(USER_UID, TRANSACTION_UID);

        // then
        verifyNoInteractions(walletService);
        verify(transactionMetrics).finishedAfterCommit(TransactionPaymentType.DEPOSIT, TransactionStatus.FAILED);
    }

    @Test
    @DisplayName("given a transaction already finished by its outcome, when it is cancelled, then TRANSACTION_NOT_CANCELLABLE and nothing moves")
    void finishedIsNotCancellable() {
        // given
        givenOwn(transaction(TransactionPaymentType.DEPOSIT, FEE));
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.FAILED, "CANCELLED", 0);

        // when / then
        assertNotCancellable();
        verifyNoInteractions(walletService);
    }

    @Test
    @DisplayName("given a transfer, when it is cancelled, then TRANSACTION_NOT_CANCELLABLE and its row is not touched")
    void transferIsNotCancellable() {
        // given
        givenOwn(transaction(TransactionPaymentType.TRANSFER, FEE));

        // when / then
        assertNotCancellable();
        verify(transactionRepository, never()).finishPending(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("given another user's transaction, when it is cancelled, then TRANSACTION_NOT_FOUND")
    void foreignTransactionNotFound() {
        // given
        when(transactionRepository.findByUidAndUserUid(TRANSACTION_UID, USER_UID)).thenReturn(Optional.empty());

        // when / then
        assertThatThrownBy(() -> transactionService.cancelTransaction(USER_UID, TRANSACTION_UID))
                .isInstanceOfSatisfying(TransactionServiceException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TRANSACTION_NOT_FOUND));
    }

    @Test
    @DisplayName("given a PENDING deposit, when its payment fails, then one TransactionStatusChanged row FAILED with the reason, keyed to the user, in the same DB transaction")
    void finishWritesOutboxRow() {
        // given
        givenFound(transaction(TransactionPaymentType.DEPOSIT, FEE));
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.FAILED, "Bank refused", 1);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.FAILED, "Bank refused", EXTERNAL_ID);

        // then
        ArgumentCaptor<OutboxEventEntity> row = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(outboxEventRepository).save(row.capture());
        assertThat(row.getValue().getUid()).isNotNull();
        assertThat(row.getValue().getTransactionUid()).isEqualTo(TRANSACTION_UID);
        assertThat(row.getValue().getUserUid()).isEqualTo(USER_UID);
        assertThat(row.getValue().getEventType()).isEqualTo("TransactionStatusChanged");
        assertThat(row.getValue().getPayload()).contains("\"status\":\"FAILED\"", "\"type\":\"DEPOSIT\"",
                "\"failureReason\":\"Bank refused\"", TRANSACTION_UID.toString());
    }

    @Test
    @DisplayName("given an already completed deposit, when the same outcome comes again, then no second outbox row")
    void repeatWritesNoOutboxRow() {
        // given
        givenFound(transaction(TransactionPaymentType.DEPOSIT, FEE));
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.COMPLETED, null, 0);
        givenStatusNow(TransactionStatus.COMPLETED);

        // when
        transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null, EXTERNAL_ID);

        // then
        verify(outboxEventRepository, never()).save(any());
    }

    @Test
    @DisplayName("given a PENDING withdrawal, when it is cancelled, then an outbox row FAILED with the reason CANCELLED")
    void cancelWritesOutboxRow() {
        // given
        givenOwn(transaction(TransactionPaymentType.WITHDRAWAL, FEE));
        givenFinished(TransactionPaymentType.WITHDRAWAL, TransactionStatus.FAILED, "CANCELLED", 1);

        // when
        transactionService.cancelTransaction(USER_UID, TRANSACTION_UID);

        // then
        ArgumentCaptor<OutboxEventEntity> row = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(outboxEventRepository).save(row.capture());
        assertThat(row.getValue().getPayload()).contains("\"failureReason\":\"CANCELLED\"");
    }

    @Test
    @DisplayName("given a transaction keeping another provider id, when the outcome reports a different one, then PROVIDER_PAYMENT_MISMATCH: no money, no event, counted")
    void outcomeWithOtherProviderIdChangesNothing() {
        // given
        TransactionEntity transaction = transaction(TransactionPaymentType.DEPOSIT, FEE);
        transaction.setExternalId(UUID.randomUUID());
        givenFound(transaction);
        givenFinished(TransactionPaymentType.DEPOSIT, TransactionStatus.COMPLETED, null, 0);
        givenOwn(transaction);

        // when / then
        assertThatThrownBy(() -> transactionService.finishPayment(TRANSACTION_UID, TransactionStatus.COMPLETED, null,
                EXTERNAL_ID))
                .isInstanceOfSatisfying(TransactionServiceException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.PROVIDER_PAYMENT_MISMATCH));
        verify(transactionMetrics).providerPaymentMismatch(TransactionPaymentType.DEPOSIT);
        verify(transactionMetrics, never()).finishedAfterCommit(any(), any());
        verifyNoInteractions(walletService, outboxEventRepository);
    }

    @Test
    @DisplayName("given an empty provider id, when individuals-api sets it, then it is written once and returned")
    void providerPaymentWrittenOnce() {
        // given
        when(transactionRepository.setProviderPaymentIfEmpty(TRANSACTION_UID, USER_UID, EXTERNAL_ID))
                .thenReturn(1);

        // when
        transactionService.setProviderPayment(USER_UID, TRANSACTION_UID, EXTERNAL_ID);

        // then
        verify(transactionMapper).toProviderPaymentResponse(TRANSACTION_UID, EXTERNAL_ID);
        verify(transactionMetrics, never()).providerPaymentMismatch(any());
    }

    @Test
    @DisplayName("given the same provider id stored already, when it is set again, then 200 with it: a repeat or the event came first")
    void sameProviderPaymentIsRepeat() {
        // given
        TransactionEntity transaction = transaction(TransactionPaymentType.DEPOSIT, FEE);
        transaction.setExternalId(EXTERNAL_ID);
        givenOwn(transaction);

        // when
        transactionService.setProviderPayment(USER_UID, TRANSACTION_UID, EXTERNAL_ID);

        // then
        verify(transactionMapper).toProviderPaymentResponse(TRANSACTION_UID, EXTERNAL_ID);
    }

    @Test
    @DisplayName("given another provider id stored, when a different one is set, then PROVIDER_PAYMENT_MISMATCH and counted, nothing changes")
    void otherProviderPaymentIsMismatch() {
        // given
        TransactionEntity transaction = transaction(TransactionPaymentType.WITHDRAWAL, FEE);
        transaction.setExternalId(UUID.randomUUID());
        givenOwn(transaction);

        // when / then
        assertThatThrownBy(() -> transactionService.setProviderPayment(USER_UID, TRANSACTION_UID, EXTERNAL_ID))
                .isInstanceOfSatisfying(TransactionServiceException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.PROVIDER_PAYMENT_MISMATCH));
        verify(transactionMetrics).providerPaymentMismatch(TransactionPaymentType.WITHDRAWAL);
    }

    @Test
    @DisplayName("given a transfer, when a provider id is set for it, then TRANSACTION_NOT_FOUND: a transfer never reaches the provider")
    void transferHasNoProviderPayment() {
        // given
        givenOwn(transaction(TransactionPaymentType.TRANSFER, FEE));

        // when / then
        assertThatThrownBy(() -> transactionService.setProviderPayment(USER_UID, TRANSACTION_UID, EXTERNAL_ID))
                .isInstanceOfSatisfying(TransactionServiceException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TRANSACTION_NOT_FOUND));
    }

    private void assertNotCancellable() {
        assertThatThrownBy(() -> transactionService.cancelTransaction(USER_UID, TRANSACTION_UID))
                .isInstanceOfSatisfying(TransactionServiceException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TRANSACTION_NOT_CANCELLABLE));
    }

    private void givenFound(TransactionEntity transaction) {
        when(transactionRepository.findById(TRANSACTION_UID)).thenReturn(Optional.of(transaction));
    }

    private void givenOwn(TransactionEntity transaction) {
        when(transactionRepository.findByUidAndUserUid(TRANSACTION_UID, USER_UID)).thenReturn(Optional.of(transaction));
    }

    private void givenStatusNow(TransactionStatus status) {
        TransactionEntity reread = transaction(TransactionPaymentType.DEPOSIT, FEE);
        reread.setStatus(status);
        when(transactionRepository.findByUidAndUserUid(TRANSACTION_UID, USER_UID)).thenReturn(Optional.of(reread));
    }

    private void givenFinished(TransactionPaymentType type, TransactionStatus status, String failureReason,
                               int updated) {
        when(transactionRepository.finishPending(eq(TRANSACTION_UID), eq(USER_UID), eq(type.name()), eq(status),
                eq(failureReason), any(), any())).thenReturn(updated);
    }

    private static TransactionEntity transaction(TransactionPaymentType type, BigDecimal fee) {
        TransactionEntity transaction = new TransactionEntity();
        transaction.setUid(TRANSACTION_UID);
        transaction.setUserUid(USER_UID);
        transaction.setWalletUid(WALLET_UID);
        transaction.setType(type);
        transaction.setAmount(AMOUNT);
        transaction.setFee(fee);
        transaction.setStatus(TransactionStatus.PENDING);
        return transaction;
    }
}
