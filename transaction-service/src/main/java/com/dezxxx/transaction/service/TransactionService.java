package com.dezxxx.transaction.service;

import com.dezxxx.transaction.api.model.*;
import com.dezxxx.transaction.config.FeeProperties;
import com.dezxxx.transaction.config.OfferTokenProperties;
import com.dezxxx.transaction.config.TransferProperties;
import com.dezxxx.transaction.entity.outbox.OutboxEventEntity;
import com.dezxxx.transaction.entity.transaction.TransactionEntity;
import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.entity.wallet.WalletEntity;
import com.dezxxx.transaction.exception.ErrorCode;
import com.dezxxx.transaction.exception.TransactionServiceException;
import com.dezxxx.transaction.kafka.TransactionStatusChangedPayload;
import com.dezxxx.transaction.mapper.TransactionMapper;
import com.dezxxx.transaction.metrics.TransactionMetrics;
import com.dezxxx.transaction.repository.OutboxEventRepository;
import com.dezxxx.transaction.repository.PendingTransactionRepository;
import com.dezxxx.transaction.repository.TransactionRepository;
import com.dezxxx.transaction.repository.TransactionSpecifications;
import com.dezxxx.transaction.token.OfferTerms;
import com.dezxxx.transaction.token.OfferTokenSigner;
import com.dezxxx.transaction.validation.DateRangeValidator;
import com.dezxxx.transaction.validation.OfferTokenValidator;
import io.micrometer.observation.annotation.Observed;
import io.micrometer.tracing.Link;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@EnableConfigurationProperties({FeeProperties.class, TransferProperties.class})
public class TransactionService {

    private static final String OPERATIONS = "transaction.operations";

    private static final String TRACEPARENT = "traceparent";

    private static final String OFFER_LINK = "offer.link";

    private static final int MONEY_SCALE = 2;

    private static final String CANCELLED = "CANCELLED";

    private static final String TRANSACTION_STATUS_CHANGED = "TransactionStatusChanged";

    // newest first; uid breaks the ties of one created_at, so pages never overlap
    private static final Sort NEWEST_FIRST = Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("uid"));

    private final TransactionRepository transactionRepository;
    private final PendingTransactionRepository pendingTransactionRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final WalletService walletService;
    private final FeeProperties feeProperties;
    private final TransferProperties transferProperties;
    private final TransactionMapper transactionMapper;
    private final DateRangeValidator dateRangeValidator;
    private final Tracer tracer;
    private final Propagator propagator;
    private final OfferTokenSigner offerTokenSigner;
    private final OfferTokenValidator offerTokenValidator;
    private final OfferTokenProperties offerTokenProperties;
    private final TransactionMetrics transactionMetrics;
    private final Clock clock;

    @Observed(name = OPERATIONS, contextualName = "transactionService.initDeposit", lowCardinalityKeyValues = {"operation", "initDeposit"})
    // the method and the country are sealed as they come: individuals-api checks them in payment-service
    public TransactionInitResponseDto initDeposit(UUID userUid, DepositInitRequestDto request) {
        WalletEntity wallet = walletService.getActiveWallet(request.getWalletUid(), userUid);
        BigDecimal fee = fee(TransactionPaymentType.DEPOSIT, request.getAmount());
        return issueOffer(userUid, TransactionPaymentType.DEPOSIT, wallet, null, request.getAmount(), fee, null,
                request.getPaymentMethodId(), request.getCountry());
    }

    // committed before individuals-api creates the payment with its id: the outcome event always finds it
    @Transactional
    @Observed(name = OPERATIONS, contextualName = "transactionService.confirmDeposit", lowCardinalityKeyValues = {"operation", "confirmDeposit"})
    public TransactionConfirmResponseDto confirmDeposit(UUID userUid, DepositConfirmRequestDto request) {
        OfferTerms terms = offerTokenValidator.validate(request.getOfferToken(), userUid,
                TransactionPaymentType.DEPOSIT);
        linkToOffer(terms);
        UUID transactionId = UUID.randomUUID();
        boolean claimed = transactionRepository.claimDepositRequestId(transactionId, userUid, terms.walletUid(),
                terms.amount(), terms.fee(), terms.paymentMethodId(), terms.country(), terms.requestId()).isPresent();
        if (!claimed) {
            return repeatedConfirm(userUid, terms);
        }

        // an exception from here on rolls back the claim: the requestId is free again
        requireNotExpired(terms);
        walletService.getActiveWallet(terms.walletUid(), userUid);

        log.info("Deposit {} of user {} is PENDING", transactionId, userUid);
        return transactionMapper.toPaymentConfirmResponse(transactionId, TransactionStatus.PENDING,
                paymentAmount(terms), terms);
    }

    @Observed(name = OPERATIONS, contextualName = "transactionService.initWithdrawal", lowCardinalityKeyValues = {"operation", "initWithdrawal"})
    public TransactionInitResponseDto initWithdrawal(UUID userUid, WithdrawalInitRequestDto request) {
        WalletEntity wallet = walletService.getActiveWallet(request.getWalletUid(), userUid);
        BigDecimal fee = fee(TransactionPaymentType.WITHDRAWAL, request.getAmount());
        requireFunds(wallet, total(request.getAmount(), fee));
        return issueOffer(userUid, TransactionPaymentType.WITHDRAWAL, wallet, null, request.getAmount(), fee, null,
                null, null);
    }

    @Transactional
    @Observed(name = OPERATIONS, contextualName = "transactionService.confirmWithdrawal", lowCardinalityKeyValues = {"operation", "confirmWithdrawal"})
    public TransactionConfirmResponseDto confirmWithdrawal(UUID userUid, WithdrawalConfirmRequestDto request) {
        OfferTerms terms = offerTokenValidator.validate(request.getOfferToken(), userUid,
                TransactionPaymentType.WITHDRAWAL);
        linkToOffer(terms);
        UUID transactionId = UUID.randomUUID();
        boolean claimed = transactionRepository.claimWithdrawalRequestId(transactionId, userUid,
                terms.walletUid(), terms.amount(), terms.fee(), terms.requestId()).isPresent();
        if (!claimed) {
            return repeatedConfirm(userUid, terms);
        }

        // an exception from here on rolls back the claim and the debit: the requestId is free again
        requireNotExpired(terms);
        WalletEntity wallet = walletService.lockActiveWallet(terms.walletUid(), userUid);
        BigDecimal total = total(terms.amount(), terms.fee());
        requireFunds(wallet, total);
        walletService.debit(terms.walletUid(), userUid, total);

        log.info("Withdrawal {} of user {} is PENDING, {} reserved", transactionId, userUid, total);
        return transactionMapper.toPaymentConfirmResponse(transactionId, TransactionStatus.PENDING,
                paymentAmount(terms), terms);
    }

    @Observed(name = OPERATIONS, contextualName = "transactionService.initTransfer", lowCardinalityKeyValues = {"operation", "initTransfer"})
    public TransactionInitResponseDto initTransfer(UUID userUid, TransferInitRequestDto request) {
        WalletEntity source = walletService.getActiveWallets(request.getWalletUid(), request.getTargetWalletUid(),
                userUid, request.getSourceCode(), request.getDestinationCode());
        Conversion conversion = conversion(request);
        BigDecimal fee = fee(TransactionPaymentType.TRANSFER, request.getAmount());
        requireFunds(source, total(request.getAmount(), fee));
        return issueOffer(userUid, TransactionPaymentType.TRANSFER, source, request.getTargetWalletUid(),
                request.getAmount(), fee, conversion, null, null);
    }

    @Transactional
    @Observed(name = OPERATIONS, contextualName = "transactionService.confirmTransfer", lowCardinalityKeyValues = {"operation", "confirmTransfer"})
    public TransactionConfirmResponseDto confirmTransfer(UUID userUid, TransferConfirmRequestDto request) {
        OfferTerms terms = offerTokenValidator.validate(request.getOfferToken(), userUid,
                TransactionPaymentType.TRANSFER);
        linkToOffer(terms);
        UUID transactionId = UUID.randomUUID();
        boolean claimed = transactionRepository.claimTransferRequestId(transactionId, userUid, terms.walletUid(),
                terms.targetWalletUid(), terms.amount(), terms.fee(), terms.rate(), terms.targetAmount(),
                terms.requestId()).isPresent();
        if (!claimed) {
            return repeatedConfirm(userUid, terms);
        }

        // an exception from here on rolls back the claim, the debit and the credit: the requestId is free again
        requireNotExpired(terms);
        WalletEntity source = walletService.lockActiveWallets(terms.walletUid(), terms.targetWalletUid(), userUid);
        BigDecimal total = total(terms.amount(), terms.fee());
        requireFunds(source, total);
        walletService.debit(terms.walletUid(), userUid, total);
        BigDecimal credited = terms.targetAmount() == null ? terms.amount() : terms.targetAmount();
        walletService.credit(terms.targetWalletUid(), userUid, credited);
        transactionRepository.completeTransfer(transactionId, userUid, Instant.now(clock));
        transactionMetrics.finishedAfterCommit(TransactionPaymentType.TRANSFER, TransactionStatus.COMPLETED);

        log.info("Transfer {} of user {} is COMPLETED: {} from wallet {}, {} to wallet {} at rate {}, fee {}",
                transactionId, userUid, terms.amount(), terms.walletUid(), credited, terms.targetWalletUid(),
                terms.rate(), terms.fee());
        return transactionMapper.toConfirmResponse(transactionId, TransactionStatus.COMPLETED);
    }

    @Observed(name = OPERATIONS, contextualName = "transactionService.getStatus", lowCardinalityKeyValues = {"operation", "getStatus"})
    public TransactionStatusResponseDto getTransactionStatus(UUID userUid, UUID transactionId) {
        TransactionEntity transaction = transactionRepository.findByUidAndUserUid(transactionId, userUid)
                .orElseThrow(() -> new TransactionServiceException(ErrorCode.TRANSACTION_NOT_FOUND));
        log.info("Transaction {} of user {} is {}", transactionId, userUid, transaction.getStatus());
        return transactionMapper.toStatusResponse(transaction);
    }

    @Observed(name = OPERATIONS, contextualName = "transactionService.search", lowCardinalityKeyValues = {"operation", "search"})
    public List<TransactionStatusResponseDto> searchTransactions(UUID userUid, UUID walletUid, TransactionTypeDto type,
                                                                 TransactionStatusDto status, OffsetDateTime dateFrom,
                                                                 OffsetDateTime dateTo, int page, int size) {
        dateRangeValidator.requireOrdered(dateFrom, dateTo);
        Specification<TransactionEntity> filters = TransactionSpecifications.ofUser(userUid)
                .and(TransactionSpecifications.ofWallet(walletUid))
                .and(TransactionSpecifications.ofType(transactionMapper.toPaymentType(type)))
                .and(TransactionSpecifications.ofStatus(transactionMapper.toTransactionStatus(status)))
                .and(TransactionSpecifications.createdFrom(transactionMapper.toInstant(dateFrom)))
                .and(TransactionSpecifications.createdBefore(transactionMapper.toInstant(dateTo)));
        List<TransactionEntity> found = transactionRepository
                .findBy(filters, query -> query.slice(PageRequest.of(page, size, NEWEST_FIRST)))
                .getContent();
        log.info("Found {} transactions of user {} on page {}", found.size(), userUid, page);
        return found.stream().map(transactionMapper::toStatusResponse).toList();
    }

    // individuals-api cancels once when the payment was not created; the outcome event may have come first
    @Transactional
    @Observed(name = OPERATIONS, contextualName = "transactionService.cancel", lowCardinalityKeyValues = {"operation", "cancel"})
    public TransactionConfirmResponseDto cancelTransaction(UUID userUid, UUID transactionId) {
        TransactionEntity transaction = transactionRepository.findByUidAndUserUid(transactionId, userUid)
                .orElseThrow(() -> new TransactionServiceException(ErrorCode.TRANSACTION_NOT_FOUND));
        if (transaction.getType() == TransactionPaymentType.TRANSFER
                || !finishPending(transaction, TransactionStatus.FAILED, CANCELLED, null)) {
            log.info("Transaction {} of user {} is a {} no longer PENDING, it cannot be cancelled", transactionId,
                    userUid, transaction.getType());
            throw new TransactionServiceException(ErrorCode.TRANSACTION_NOT_CANCELLABLE);
        }
        log.warn("Transaction {} of user {} cancelled: its payment was not created", transactionId, userUid);
        return transactionMapper.toConfirmResponse(transactionId, TransactionStatus.FAILED);
    }

    // the PENDING transactions whose payment individuals-api has to create again or ask about
    @Observed(name = OPERATIONS, contextualName = "transactionService.claimPending", lowCardinalityKeyValues = {"operation", "claimPending"})
    public List<PendingTransactionDto> claimPendingTransactions() {
        List<PendingTransactionDto> claimed = pendingTransactionRepository.claimDue().stream()
                .map(transactionMapper::toPendingTransactionDto)
                .toList();
        if (!claimed.isEmpty()) {
            log.info("{} PENDING transactions taken to recover their payments", claimed.size());
        }
        return claimed;
    }

    // payment-service knows the payment is SUCCESS, the outcome event did not finish the transaction
    @Transactional
    @Observed(name = OPERATIONS, contextualName = "transactionService.complete", lowCardinalityKeyValues = {"operation", "complete"})
    public TransactionConfirmResponseDto completeTransaction(UUID userUid, UUID transactionId,
                                                             UUID externalId) {
        TransactionEntity transaction = transactionRepository.findByUidAndUserUid(transactionId, userUid)
                .filter(found -> found.getType() != TransactionPaymentType.TRANSFER)
                .orElseThrow(() -> new TransactionServiceException(ErrorCode.TRANSACTION_NOT_FOUND));
        TransactionStatus status = applyOutcome(transaction, TransactionStatus.COMPLETED, null, externalId);
        return transactionMapper.toConfirmResponse(transactionId, status);
    }

    // the outcome of the payment: the status changes only from PENDING, so a repeated event moves no money twice.
    // The opposite outcome after a cancel (the provider took or paid the money) changes nothing: support settles it.
    // An outcome of another provider operation changes nothing either: the event goes to the DLT
    @Transactional
    @Observed(name = OPERATIONS, contextualName = "transactionService.finishPayment", lowCardinalityKeyValues = {"operation", "finishPayment"})
    public void finishPayment(UUID transactionId, TransactionStatus outcome, String failureReason,
                              UUID externalId) {
        TransactionEntity transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new TransactionServiceException(ErrorCode.TRANSACTION_NOT_FOUND,
                        "No transaction " + transactionId));
        applyOutcome(transaction, outcome, failureReason, externalId);
    }

    // returns the status the transaction has afterwards
    private TransactionStatus applyOutcome(TransactionEntity transaction, TransactionStatus outcome,
                                           String failureReason, UUID externalId) {
        if (finishPending(transaction, outcome, failureReason, externalId)) {
            log.info("Transaction {} of user {} is {}", transaction.getUid(), transaction.getUserUid(), outcome);
            return outcome;
        }
        TransactionEntity stored = storedNow(transaction);
        if (reportOtherProviderPayment(stored, externalId)) {
            throw new TransactionServiceException(ErrorCode.PROVIDER_PAYMENT_MISMATCH);
        }
        TransactionStatus current = stored.getStatus();
        if (current == outcome) {
            log.info("Transaction {} of user {} is already {}, the repeated outcome changes nothing",
                    transaction.getUid(), transaction.getUserUid(), current);
            return current;
        }
        log.error("TRANSACTION_INCONSISTENT: transaction {} of user {} is {}, but its payment ended {}",
                transaction.getUid(), transaction.getUserUid(), current, outcome);
        transactionMetrics.inconsistent(transaction.getType());
        return current;
    }

    // the mapping transaction ↔ provider operation, written once: the status is not touched, so a finished
    // transaction gets it too. The outcome event fills an empty column as well
    @Transactional
    @Observed(name = OPERATIONS, contextualName = "transactionService.setProviderPayment", lowCardinalityKeyValues = {"operation", "setProviderPayment"})
    public ProviderPaymentResponseDto setProviderPayment(UUID userUid, UUID transactionId, UUID externalId) {
        if (transactionRepository.setProviderPaymentIfEmpty(transactionId, userUid, externalId) == 1) {
            log.info("Transaction {} of user {} keeps the provider's id {}", transactionId, userUid,
                    externalId);
            return transactionMapper.toProviderPaymentResponse(transactionId, externalId);
        }
        TransactionEntity transaction = transactionRepository.findByUidAndUserUid(transactionId, userUid)
                .filter(found -> found.getType() != TransactionPaymentType.TRANSFER)
                .orElseThrow(() -> new TransactionServiceException(ErrorCode.TRANSACTION_NOT_FOUND));
        if (reportOtherProviderPayment(transaction, externalId)) {
            throw new TransactionServiceException(ErrorCode.PROVIDER_PAYMENT_MISMATCH);
        }
        return transactionMapper.toProviderPaymentResponse(transactionId, externalId);
    }

    // false: the row has left PENDING already or keeps another id of the provider. One final status = one TransactionStatusChanged, written in the
    // same DB transaction as the status and the money
    private boolean finishPending(TransactionEntity transaction, TransactionStatus status, String failureReason,
                                  UUID externalId) {
        Instant finishedAt = Instant.now(clock);
        int updated = transactionRepository.finishPending(transaction.getUid(), transaction.getUserUid(),
                transaction.getType().name(), status, failureReason, externalId, finishedAt);
        if (updated == 0) {
            return false;
        }
        moveMoney(transaction, status);
        queueStatusChanged(transaction, status, failureReason, finishedAt);
        transactionMetrics.finishedAfterCommit(transaction.getType(), status);
        return true;
    }

    // the stored id is kept as it is; a different one is a provider or support error, never overwritten
    private boolean reportOtherProviderPayment(TransactionEntity transaction, UUID externalId) {
        UUID stored = transaction.getExternalId();
        if (stored == null || externalId == null || stored.equals(externalId)) {
            return false;
        }
        log.error("PROVIDER_PAYMENT_MISMATCH: transaction {} of user {} keeps the provider's id {}, {} was reported",
                transaction.getUid(), transaction.getUserUid(), stored, externalId);
        transactionMetrics.providerPaymentMismatch(transaction.getType());
        return true;
    }

    private void queueStatusChanged(TransactionEntity transaction, TransactionStatus status, String failureReason,
                                    Instant occurredAt) {
        TransactionStatusChangedPayload payload = new TransactionStatusChangedPayload(transaction.getUid(),
                transaction.getUserUid(), transaction.getType().name(), status.name(), failureReason, occurredAt);
        OutboxEventEntity event = new OutboxEventEntity();
        event.setUid(UUID.randomUUID());
        event.setCreatedAt(occurredAt);
        event.setTransactionUid(transaction.getUid());
        event.setUserUid(transaction.getUserUid());
        event.setEventType(TRANSACTION_STATUS_CHANGED);
        event.setPayload(objectMapper.writeValueAsString(payload));
        event.setTraceparent(traceparent());
        outboxEventRepository.save(event);
    }

    private TransactionEntity storedNow(TransactionEntity transaction) {
        return transactionRepository.findByUidAndUserUid(transaction.getUid(), transaction.getUserUid())
                .orElseThrow(() -> new IllegalStateException("Transaction " + transaction.getUid() + " is gone"));
    }

    private void moveMoney(TransactionEntity transaction, TransactionStatus outcome) {
        TransactionPaymentType type = transaction.getType();
        if (type == TransactionPaymentType.DEPOSIT && outcome == TransactionStatus.COMPLETED) {
            walletService.credit(transaction.getWalletUid(), transaction.getUserUid(), transaction.getAmount());
        } else if (type == TransactionPaymentType.WITHDRAWAL && outcome == TransactionStatus.FAILED) {
            walletService.credit(transaction.getWalletUid(), transaction.getUserUid(),
                    total(transaction.getAmount(), transaction.getFee()));
        }
    }

    // the same transactionId: a repeat after a lost answer creates nothing new
    private TransactionConfirmResponseDto repeatedConfirm(UUID userUid, OfferTerms terms) {
        TransactionEntity existing = transactionRepository.findByUserUidAndRequestId(userUid, terms.requestId())
                .orElseThrow(() -> new IllegalStateException(
                        "requestId " + terms.requestId() + " is taken but not found"));
        log.info("Repeated confirm of transaction {} of user {}", existing.getUid(), userUid);
        if (existing.getType() == TransactionPaymentType.TRANSFER) {
            return transactionMapper.toConfirmResponse(existing.getUid(), existing.getStatus());
        }
        return transactionMapper.toPaymentConfirmResponse(existing.getUid(), existing.getStatus(),
                paymentAmount(terms), terms);
    }

    // a deposit charges the card amount + fee and credits the wallet the amount; a withdrawal pays out the amount,
    // the fee stays with the platform
    private static BigDecimal paymentAmount(OfferTerms terms) {
        return terms.type() == TransactionPaymentType.DEPOSIT ? total(terms.amount(), terms.fee()) : terms.amount();
    }

    private static BigDecimal total(BigDecimal amount, BigDecimal fee) {
        return amount.add(fee);
    }

    private BigDecimal fee(TransactionPaymentType type, BigDecimal amount) {
        BigDecimal rate = switch (type) {
            case DEPOSIT -> feeProperties.deposit();
            case WITHDRAWAL -> feeProperties.withdrawal();
            case TRANSFER -> feeProperties.transfer();
        };
        return amount.multiply(rate).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private void requireFunds(WalletEntity wallet, BigDecimal total) {
        if (wallet.getBalance().compareTo(total) < 0) {
            throw new TransactionServiceException(ErrorCode.INSUFFICIENT_FUNDS);
        }
    }

    private void requireNotExpired(OfferTerms terms) {
        if (terms.expiresAt().isBefore(Instant.now(clock))) {
            throw new TransactionServiceException(ErrorCode.OFFER_EXPIRED);
        }
    }

    // the wallets are already checked against the codes: no codes means one currency
    private Conversion conversion(TransferInitRequestDto request) {
        BigDecimal rate = request.getRate();
        BigDecimal rateToUsd = request.getRateToUsd();
        if (request.getSourceCode() == null) {
            if (rate != null || rateToUsd != null) {
                throw new TransactionServiceException(ErrorCode.CURRENCY_MISMATCH);
            }
            return null;
        }
        if (rate == null || rateToUsd == null) {
            throw new TransactionServiceException(ErrorCode.CURRENCY_MISMATCH);
        }
        BigDecimal amountUsd = request.getAmount().multiply(rateToUsd).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        if (amountUsd.compareTo(transferProperties.minConversionAmountUsd()) < 0) {
            throw new TransactionServiceException(ErrorCode.AMOUNT_TOO_SMALL);
        }
        BigDecimal targetAmount = request.getAmount().multiply(rate).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        if (targetAmount.signum() == 0) {
            throw new TransactionServiceException(ErrorCode.AMOUNT_TOO_SMALL);
        }
        return new Conversion(rate, targetAmount);
    }

    private TransactionInitResponseDto issueOffer(UUID userUid, TransactionPaymentType type, WalletEntity wallet,
                                                  UUID targetWalletUid, BigDecimal amount, BigDecimal fee,
                                                  Conversion conversion, UUID paymentMethodId, String country) {
        BigDecimal rate = conversion == null ? null : conversion.rate();
        BigDecimal targetAmount = conversion == null ? null : conversion.targetAmount();
        String currencyCode = wallet.getWalletType().getCurrencyCode();
        Instant expiresAt = Instant.now(clock).plus(offerTokenProperties.ttl());
        OfferTerms terms = new OfferTerms(UUID.randomUUID(), userUid, type, wallet.getUid(), targetWalletUid,
                amount, fee, rate, targetAmount, currencyCode, paymentMethodId, country, expiresAt, traceparent());
        String offerToken = offerTokenSigner.issue(terms);
        log.info("{} offer for wallet {} of user {}: requestId {}, valid until {}",
                type, wallet.getUid(), userUid, terms.requestId(), expiresAt);
        return conversion == null
                ? transactionMapper.toInitResponse(amount, fee, currencyCode, expiresAt, offerToken)
                : transactionMapper.toTransferInitResponse(amount, fee, rate, targetAmount, currencyCode, expiresAt,
                        offerToken);
    }

    // init and confirm are two requests with two traces: confirm keeps its own (individuals-api goes on with it
    // to payment-service) and a link span leads from it to the init request whose traceparent the signed offer
    // carries. A link is set only when a span starts, and the confirm span is already running, hence a child span
    private void linkToOffer(OfferTerms terms) {
        Span confirm = tracer.currentSpan();
        if (terms.traceparent() == null || confirm == null) {
            return;
        }
        // W3C traceparent: version-traceId-spanId-flags, the lowest flag bit is "sampled"
        String[] parts = terms.traceparent().split("-");
        TraceContext init = tracer.traceContextBuilder()
                .traceId(parts[1])
                .spanId(parts[2])
                .sampled((Integer.parseInt(parts[3], 16) & 1) == 1)
                .build();
        tracer.spanBuilder()
                .setParent(confirm.context())
                .name(OFFER_LINK)
                .addLink(new Link(init))
                .start()
                .end();
    }

    private String traceparent() {
        Span span = tracer.currentSpan();
        if (span == null) {
            return null;
        }
        Map<String, String> headers = new HashMap<>();
        propagator.inject(span.context(), headers, Map::put);
        return headers.get(TRACEPARENT);
    }

    private record Conversion(BigDecimal rate, BigDecimal targetAmount) {
    }
}
