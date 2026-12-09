package com.dezxxx.individuals.service;

import com.dezxxx.individuals.api.model.DepositInitRequestDto;
import com.dezxxx.individuals.api.model.TransactionConfirmResponseDto;
import com.dezxxx.individuals.api.model.TransactionInitResponseDto;
import com.dezxxx.individuals.api.model.TransferInitUserRequestDto;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.gateway.currency.CurrencyRateServiceClient;
import com.dezxxx.individuals.gateway.payment.PaymentClient;
import com.dezxxx.individuals.gateway.person.PersonClient;
import com.dezxxx.individuals.gateway.transaction.TransactionClient;
import com.dezxxx.individuals.gateway.transaction.TransactionSearch;
import com.dezxxx.individuals.mapper.TransactionMapper;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.individuals.util.CurrentUser;
import com.dezxxx.payment.client.model.PaymentMethodDto;
import com.dezxxx.payment.client.model.PaymentStatusDto;
import com.dezxxx.payment.client.model.PaymentTypeDto;
import com.dezxxx.transaction.client.model.DepositConfirmRequestDto;
import com.dezxxx.transaction.client.model.TransactionStatusDto;
import com.dezxxx.transaction.client.model.TransactionStatusResponseDto;
import com.dezxxx.transaction.client.model.TransferConfirmRequestDto;
import com.dezxxx.transaction.client.model.TransferInitRequestDto;
import com.dezxxx.transaction.client.model.WalletResponseDto;
import com.dezxxx.transaction.client.model.WithdrawalConfirmRequestDto;
import com.dezxxx.transaction.client.model.WithdrawalInitRequestDto;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor
public class TransactionService {

    private static final String USD = "USD";

    private final TransactionClient transactionClient;
    private final CurrencyRateServiceClient currencyRateServiceClient;
    private final PersonClient personClient;
    private final PaymentClient paymentClient;
    private final TransactionMapper transactionMapper;
    private final AuthMetrics metrics;

    // person-service gives the country, transaction-service seals the method and the country into the offerToken,
    // payment-service checks the method against the wallet currency, the country and the total with the fee
    public Mono<TransactionInitResponseDto> initDeposit(Jwt jwt, DepositInitRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> personClient.findCountry(userUid)
                        .flatMap(country -> transactionClient.initDeposit(userUid,
                                        transactionMapper.toDepositInitRequest(request, country))
                                .flatMap(terms -> requireApplicableMethod(terms, request.getPaymentMethodId(),
                                        country))))
                .map(transactionMapper::toTransactionInitResponse);
    }

    public Mono<TransactionConfirmResponseDto> confirmDeposit(Jwt jwt, DepositConfirmRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.confirmDeposit(userUid, request)
                        .flatMap(confirmed -> createPaymentOrCancel(userUid, confirmed, PaymentTypeDto.DEPOSIT)));
    }

    public Mono<TransactionInitResponseDto> initWithdrawal(Jwt jwt, WithdrawalInitRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.initWithdrawal(userUid, request))
                .map(transactionMapper::toTransactionInitResponse);
    }

    public Mono<TransactionConfirmResponseDto> confirmWithdrawal(Jwt jwt, WithdrawalConfirmRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.confirmWithdrawal(userUid, request)
                        .flatMap(confirmed -> createPaymentOrCancel(userUid, confirmed, PaymentTypeDto.WITHDRAWAL)));
    }

    public Mono<TransactionInitResponseDto> initTransfer(Jwt jwt, TransferInitUserRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.getWalletsByUserUid(userUid)
                        .flatMap(wallets -> withRates(request, wallets))
                        .flatMap(transfer -> transactionClient.initTransfer(userUid, transfer)))
                .map(transactionMapper::toTransactionInitResponse);
    }

    public Mono<TransactionConfirmResponseDto> confirmTransfer(Jwt jwt, TransferConfirmRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.confirmTransfer(userUid, request)
                        .doOnSuccess(confirmed -> log.info("Confirmed transfer {} of {}: {}",
                                confirmed.getTransactionId(), userUid, confirmed.getStatus())))
                .map(transactionMapper::toTransactionConfirmResponse);
    }

    public Mono<TransactionStatusResponseDto> getTransactionStatus(Jwt jwt, UUID transactionId) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.getTransactionStatus(userUid, transactionId));
    }

    public Mono<List<TransactionStatusResponseDto>> searchTransactions(Jwt jwt, TransactionSearch search) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.searchTransactions(userUid, search));
    }

    private Mono<com.dezxxx.transaction.client.model.TransactionInitResponseDto> requireApplicableMethod(
            com.dezxxx.transaction.client.model.TransactionInitResponseDto terms, UUID paymentMethodId,
            String country) {
        return paymentClient.getPaymentMethods(terms.getCurrencyCode(), country)
                .flatMap(methods -> {
                    if (isMethodAvailableFor(methods, paymentMethodId, terms.getTotal())) {
                        return Mono.just(terms);
                    }
                    log.info("Payment method {} does not fit {} {} in {}", paymentMethodId, terms.getTotal(),
                            terms.getCurrencyCode(), country);
                    return Mono.error(new ApiException(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE));
                });
    }

    // the saga after the transaction exists: the payment is created, or the transaction is cancelled once.
    // A finished transaction (a repeated confirm) is returned as it is; a client gone mid-way cancels too
    private Mono<TransactionConfirmResponseDto> createPaymentOrCancel(
            UUID userUid, com.dezxxx.transaction.client.model.TransactionConfirmResponseDto confirmed,
            PaymentTypeDto type) {
        log.info("Confirmed {} {} of {}: {}", type, confirmed.getTransactionId(), userUid, confirmed.getStatus());
        if (confirmed.getStatus() != TransactionStatusDto.PENDING) {
            return Mono.just(transactionMapper.toTransactionConfirmResponse(confirmed));
        }
        return paymentClient.createPayment(transactionMapper.toCreatePaymentRequest(userUid, confirmed, type))
                .map(payment -> payment.getStatus() != PaymentStatusDto.FAILED)
                .onErrorResume(ex -> {
                    log.warn("The payment of transaction {} was not created: {}", confirmed.getTransactionId(),
                            ex.getMessage());
                    return Mono.just(false);
                })
                .flatMap(created -> created
                        ? Mono.just(transactionMapper.toTransactionConfirmResponse(confirmed))
                        : cancel(userUid, confirmed.getTransactionId()))
                .doOnCancel(() -> cancelAfterDisconnect(userUid, confirmed.getTransactionId()));
    }

    // once, no retries: a repeated confirm or the alert on a long PENDING covers a lost cancel
    private Mono<TransactionConfirmResponseDto> cancel(UUID userUid, UUID transactionId) {
        return transactionClient.cancelTransaction(userUid, transactionId)
                .map(cancelled -> {
                    log.warn("Transaction {} of {} cancelled: its payment was not created", transactionId, userUid);
                    metrics.compensationDone();
                    return transactionMapper.toTransactionConfirmResponse(cancelled);
                })
                .onErrorResume(ex -> notCancelled(ex, userUid, transactionId));
    }

    // TRANSACTION_NOT_CANCELLABLE: the outcome event came first, the transaction is returned as it is
    private Mono<TransactionConfirmResponseDto> notCancelled(Throwable ex, UUID userUid, UUID transactionId) {
        if (ex instanceof ApiException apiException
                && apiException.getErrorCode() == ErrorCode.TRANSACTION_NOT_CANCELLABLE) {
            log.info("Transaction {} got its outcome before the cancel", transactionId);
            return transactionClient.getTransactionStatus(userUid, transactionId)
                    .map(transactionMapper::toTransactionConfirmResponse);
        }
        log.error("PAYMENT_NOT_COMPENSATED: transaction {} of {} stays PENDING, its payment was not created",
                transactionId, userUid, ex);
        metrics.compensationFailed();
        return Mono.error(new ApiException(ErrorCode.PAYMENT_NOT_COMPENSATED));
    }

    // the request is gone, so the cancel runs on its own subscription; its failure is already logged and counted
    private void cancelAfterDisconnect(UUID userUid, UUID transactionId) {
        log.warn("The client left during the confirm of transaction {}; cancelling it", transactionId);
        cancel(userUid, transactionId).onErrorComplete().subscribe();
    }

    private static boolean isMethodAvailableFor(List<PaymentMethodDto> methods, UUID paymentMethodId, BigDecimal total) {
        return methods.stream()
                .filter(method -> method.getUid().equals(paymentMethodId))
                .anyMatch(method -> total.compareTo(method.getMinAmount()) >= 0
                        && total.compareTo(method.getMaxAmount()) <= 0);
    }

    // a wallet not among the user's goes without rates: transaction-service gives the exact refusal
    private Mono<TransferInitRequestDto> withRates(TransferInitUserRequestDto request, List<WalletResponseDto> wallets) {
        String sourceCode = currencyOf(wallets, request.getWalletUid());
        String destinationCode = currencyOf(wallets, request.getTargetWalletUid());
        if (sourceCode == null || destinationCode == null || sourceCode.equals(destinationCode)) {
            return Mono.just(transfer(request));
        }
        return Mono.zip(currencyRateServiceClient.getRate(sourceCode, destinationCode), rateToUsd(sourceCode),
                (rate, rateToUsd) -> transfer(request)
                        .sourceCode(sourceCode)
                        .destinationCode(destinationCode)
                        .rate(rate)
                        .rateToUsd(rateToUsd));
    }

    // transaction-service checks the minimum conversion amount in USD with this rate
    private Mono<BigDecimal> rateToUsd(String sourceCode) {
        return USD.equals(sourceCode) ? Mono.just(BigDecimal.ONE) : currencyRateServiceClient.getRate(sourceCode, USD);
    }

    private static TransferInitRequestDto transfer(TransferInitUserRequestDto request) {
        return new TransferInitRequestDto(request.getWalletUid(), request.getTargetWalletUid(), request.getAmount());
    }

    private static String currencyOf(List<WalletResponseDto> wallets, UUID walletUid) {
        return wallets.stream()
                .filter(wallet -> wallet.getUid().equals(walletUid))
                .map(WalletResponseDto::getCurrencyCode)
                .findFirst()
                .orElse(null);
    }
}
