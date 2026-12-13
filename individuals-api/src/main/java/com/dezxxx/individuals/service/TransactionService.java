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
import com.dezxxx.payment.client.model.PaymentDto;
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
                .flatMap(userUid -> finishEvenIfClientLeaves(transactionClient.confirmDeposit(userUid, request)
                        .flatMap(confirmed -> createPaymentOrCancel(userUid, confirmed, PaymentTypeDto.DEPOSIT))));
    }

    public Mono<TransactionInitResponseDto> initWithdrawal(Jwt jwt, WithdrawalInitRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> transactionClient.initWithdrawal(userUid, request))
                .map(transactionMapper::toTransactionInitResponse);
    }

    public Mono<TransactionConfirmResponseDto> confirmWithdrawal(Jwt jwt, WithdrawalConfirmRequestDto request) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> finishEvenIfClientLeaves(transactionClient.confirmWithdrawal(userUid, request)
                        .flatMap(confirmed -> createPaymentOrCancel(userUid, confirmed, PaymentTypeDto.WITHDRAWAL))));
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

    // the saga after the transaction exists. A finished transaction (a repeated confirm) is returned as it is;
    // a created payment gets its provider id kept, a refused one cancels the transaction, an unknown outcome leaves
    // it PENDING
    private Mono<TransactionConfirmResponseDto> createPaymentOrCancel(
            UUID userUid, com.dezxxx.transaction.client.model.TransactionConfirmResponseDto confirmed,
            PaymentTypeDto type) {
        log.info("Confirmed {} {} of {}: {}, payment_key {}", type, confirmed.getTransactionId(), userUid,
                confirmed.getStatus(), confirmed.getPaymentKey());
        if (confirmed.getStatus() != TransactionStatusDto.PENDING) {
            return Mono.just(transactionMapper.toTransactionConfirmResponse(confirmed));
        }
        UUID transactionId = confirmed.getTransactionId();
        UUID paymentKey = confirmed.getPaymentKey();
        return paymentClient
                .createPayment(transactionMapper.toCreatePaymentRequest(userUid, confirmed, type))
                .flatMap(result -> switch (result.outcome()) {
                    case CREATED -> keepProviderPayment(userUid, transactionId, result.payment())
                            .thenReturn(transactionMapper.toTransactionConfirmResponse(confirmed));
                    case REFUSED -> cancel(userUid, transactionId, paymentKey);
                    case OUTCOME_UNKNOWN -> {
                        log.warn("The payment {} of transaction {} may exist, the transaction stays PENDING until the "
                                + "webhook or the reconciliation", paymentKey, transactionId);
                        yield Mono.just(transactionMapper.toTransactionConfirmResponse(confirmed));
                    }
                });
    }

    // a closed connection cancels the subscription and would stop the saga half way, with the money reserved:
    // cache() keeps the work running without its subscriber, the context carries the request's trace into it
    private static <T> Mono<T> finishEvenIfClientLeaves(Mono<T> saga) {
        return Mono.deferContextual(context -> saga.contextWrite(context).cache());
    }

    // once, no retries: the outcome event fills an empty column too, so a failure here is only logged
    private Mono<Void> keepProviderPayment(UUID userUid, UUID transactionId, PaymentDto payment) {
        return Mono.justOrEmpty(payment.getProviderPaymentId())
                .flatMap(providerPaymentId -> transactionClient.setProviderPayment(userUid, transactionId,
                        providerPaymentId))
                .then()
                .onErrorResume(ex -> {
                    if (ex instanceof ApiException apiException
                            && apiException.getErrorCode() == ErrorCode.PROVIDER_PAYMENT_MISMATCH) {
                        log.error("PROVIDER_PAYMENT_MISMATCH: transaction {} keeps another id than {} of payment {}",
                                transactionId, payment.getProviderPaymentId(), payment.getPaymentKey());
                    } else {
                        log.warn("The provider's id {} was not kept with transaction {}: {}",
                                payment.getProviderPaymentId(), transactionId, ex.getMessage());
                    }
                    return Mono.empty();
                });
    }

    // once, no retries: a repeated confirm or the alert on a long PENDING covers a lost cancel
    private Mono<TransactionConfirmResponseDto> cancel(UUID userUid, UUID transactionId, UUID paymentKey) {
        return transactionClient.cancelTransaction(userUid, transactionId)
                .map(cancelled -> {
                    log.warn("Transaction {} of {} cancelled, payment_key {}", transactionId, userUid, paymentKey);
                    metrics.compensationDone();
                    return transactionMapper.toTransactionConfirmResponse(cancelled);
                })
                .onErrorResume(ex -> notCancelled(ex, userUid, transactionId, paymentKey));
    }

    // TRANSACTION_NOT_CANCELLABLE: the outcome event came first, the transaction is returned as it is
    private Mono<TransactionConfirmResponseDto> notCancelled(Throwable ex, UUID userUid, UUID transactionId,
                                                             UUID paymentKey) {
        if (ex instanceof ApiException apiException
                && apiException.getErrorCode() == ErrorCode.TRANSACTION_NOT_CANCELLABLE) {
            log.info("Transaction {} got its outcome before the cancel", transactionId);
            return transactionClient.getTransactionStatus(userUid, transactionId)
                    .map(transactionMapper::toTransactionConfirmResponse);
        }
        log.error("PAYMENT_NOT_COMPENSATED: transaction {} of {} stays PENDING, payment_key {}: {}",
                transactionId, userUid, paymentKey, ex.getMessage(), ex);
        metrics.compensationFailed();
        return Mono.error(new ApiException(ErrorCode.PAYMENT_NOT_COMPENSATED));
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
