package com.dezxxx.transaction.mapper;

import com.dezxxx.transaction.api.model.PendingTransactionDto;
import com.dezxxx.transaction.api.model.ProviderPaymentResponseDto;
import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.api.model.TransactionInitResponseDto;
import com.dezxxx.transaction.api.model.TransactionStatusDto;
import com.dezxxx.transaction.api.model.TransactionStatusResponseDto;
import com.dezxxx.transaction.api.model.TransactionTypeDto;
import com.dezxxx.transaction.entity.transaction.PendingTransaction;
import com.dezxxx.transaction.entity.transaction.TransactionEntity;
import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.token.OfferTerms;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class TransactionMapper {

    public TransactionInitResponseDto toInitResponse(BigDecimal amount,
                                                     BigDecimal fee,
                                                     String currencyCode,
                                                     Instant expiresAt,
                                                     String offerToken) {
        return new TransactionInitResponseDto()
                .currencyCode(currencyCode)
                .amount(amount)
                .fee(fee)
                .total(amount.add(fee))
                .expiresAt(expiresAt.atOffset(ZoneOffset.UTC))
                .offerToken(offerToken);
    }

    public TransactionInitResponseDto toTransferInitResponse(BigDecimal amount,
                                                             BigDecimal fee,
                                                             BigDecimal rate,
                                                             BigDecimal targetAmount,
                                                             String currencyCode,
                                                             Instant expiresAt,
                                                             String offerToken) {
        return toInitResponse(amount, fee, currencyCode, expiresAt, offerToken)
                .rate(rate)
                .targetAmount(targetAmount);
    }

    public ProviderPaymentResponseDto toProviderPaymentResponse(UUID transactionId, UUID externalId) {
        return new ProviderPaymentResponseDto()
                .transactionId(transactionId)
                .externalId(externalId);
    }

    public TransactionConfirmResponseDto toConfirmResponse(UUID transactionId, TransactionStatus status) {
        return new TransactionConfirmResponseDto()
                .transactionId(transactionId)
                .status(TransactionStatusDto.fromValue(status.name()));
    }

    // what individuals-api needs to create the payment; the method and the country are null for a withdrawal
    public TransactionConfirmResponseDto toPaymentConfirmResponse(UUID transactionId, TransactionStatus status,
                                                                  BigDecimal paymentAmount, OfferTerms terms) {
        return toConfirmResponse(transactionId, status)
                .amount(paymentAmount)
                .currencyCode(terms.currencyCode())
                .paymentMethodId(terms.paymentMethodId())
                .country(terms.country());
    }

    public PendingTransactionDto toPendingTransactionDto(PendingTransaction pending) {
        return new PendingTransactionDto()
                .userUid(pending.userUid())
                .type(TransactionTypeDto.valueOf(pending.type().name()))
                .transaction(toConfirmResponse(pending.uid(), TransactionStatus.PENDING)
                        .amount(pending.amount())
                        .currencyCode(pending.currencyCode())
                        .paymentMethodId(pending.paymentMethodId())
                        .country(pending.country()));
    }

    public TransactionStatusResponseDto toStatusResponse(TransactionEntity transaction) {
        return new TransactionStatusResponseDto()
                .transactionId(transaction.getUid())
                .type(TransactionTypeDto.valueOf(transaction.getType().name()))
                .status(TransactionStatusDto.fromValue(transaction.getStatus().name()))
                .walletUid(transaction.getWalletUid())
                .targetWalletUid(transaction.getTargetWalletUid())
                .amount(transaction.getAmount())
                .fee(transaction.getFee())
                .rate(transaction.getRate())
                .targetAmount(transaction.getTargetAmount())
                .failureReason(transaction.getFailureReason())
                .createdAt(transaction.getCreatedAt().atOffset(ZoneOffset.UTC));
    }

    public TransactionPaymentType toPaymentType(TransactionTypeDto type) {
        return type == null ? null : TransactionPaymentType.valueOf(type.name());
    }

    public TransactionStatus toTransactionStatus(TransactionStatusDto status) {
        return status == null ? null : TransactionStatus.valueOf(status.name());
    }

    public Instant toInstant(OffsetDateTime dateTime) {
        return dateTime == null ? null : dateTime.toInstant();
    }
}
