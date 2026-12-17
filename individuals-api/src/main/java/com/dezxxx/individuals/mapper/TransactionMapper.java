package com.dezxxx.individuals.mapper;

import com.dezxxx.individuals.api.model.DepositInitRequestDto;
import com.dezxxx.individuals.api.model.TransactionConfirmResponseDto;
import com.dezxxx.individuals.api.model.TransactionInitResponseDto;
import com.dezxxx.payment.client.model.CreatePaymentRequestDto;
import com.dezxxx.payment.client.model.PaymentTypeDto;
import com.dezxxx.transaction.client.model.TransactionStatusResponseDto;
import com.dezxxx.transaction.client.model.TransactionTypeDto;
import java.util.UUID;
import org.springframework.stereotype.Component;

// our contract and transaction-service's share a name but not the fields: the user never sends the country and
// never sees the wallet currency field, so the classes of the two sides are named in full here
@Component
public class TransactionMapper {

    public com.dezxxx.transaction.client.model.DepositInitRequestDto toDepositInitRequest(
            DepositInitRequestDto request, String countryAlpha3) {
        return new com.dezxxx.transaction.client.model.DepositInitRequestDto()
                .walletUid(request.getWalletUid())
                .amount(request.getAmount())
                .paymentMethodId(request.getPaymentMethodId())
                .country(countryAlpha3);
    }

    public TransactionInitResponseDto toTransactionInitResponse(
            com.dezxxx.transaction.client.model.TransactionInitResponseDto terms) {
        return new TransactionInitResponseDto()
                .amount(terms.getAmount())
                .fee(terms.getFee())
                .total(terms.getTotal())
                .expiresAt(terms.getExpiresAt())
                .offerToken(terms.getOfferToken())
                .rate(terms.getRate())
                .targetAmount(terms.getTargetAmount());
    }

    public TransactionConfirmResponseDto toTransactionConfirmResponse(
            com.dezxxx.transaction.client.model.TransactionConfirmResponseDto confirmed) {
        return new TransactionConfirmResponseDto()
                .transactionId(confirmed.getTransactionId())
                .status(confirmed.getStatus());
    }

    public TransactionConfirmResponseDto toTransactionConfirmResponse(TransactionStatusResponseDto transaction) {
        return new TransactionConfirmResponseDto()
                .transactionId(transaction.getTransactionId())
                .status(transaction.getStatus());
    }

    public PaymentTypeDto toPaymentType(TransactionTypeDto type) {
        return PaymentTypeDto.valueOf(type.name());
    }

    // everything comes from the confirm answer: the id the payment is known by, the amount the provider charges (with the fee for a deposit),
    // the method and the country sealed at init; a withdrawal has neither
    public CreatePaymentRequestDto toCreatePaymentRequest(
            UUID userUid, com.dezxxx.transaction.client.model.TransactionConfirmResponseDto confirmed,
            PaymentTypeDto type) {
        return new CreatePaymentRequestDto()
                .transactionUid(confirmed.getTransactionId())
                .userUid(userUid)
                .type(type)
                .amount(confirmed.getAmount())
                .currencyCode(confirmed.getCurrencyCode())
                .paymentMethodId(confirmed.getPaymentMethodId())
                .country(confirmed.getCountry());
    }
}
