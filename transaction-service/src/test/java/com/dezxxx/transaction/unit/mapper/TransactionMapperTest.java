package com.dezxxx.transaction.unit.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.api.model.TransactionInitResponseDto;
import com.dezxxx.transaction.api.model.TransactionStatusDto;
import com.dezxxx.transaction.api.model.TransactionStatusResponseDto;
import com.dezxxx.transaction.api.model.TransactionTypeDto;
import com.dezxxx.transaction.entity.transaction.TransactionEntity;
import com.dezxxx.transaction.entity.transaction.TransactionPaymentType;
import com.dezxxx.transaction.entity.transaction.TransactionStatus;
import com.dezxxx.transaction.mapper.TransactionMapper;
import com.dezxxx.transaction.token.OfferTerms;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TransactionMapper")
class TransactionMapperTest {

    private static final UUID USER_UID = UUID.fromString("6f1d2a4e-8c3b-4a7f-9e2d-1b5c7a9f0e33");

    private static final UUID WALLET_UID = UUID.fromString("3b2f9c1a-5d4e-4f6a-8b7c-9d0e1f2a3b4c");

    private static final UUID TRANSACTION_UID = UUID.fromString("9c8b7a6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d");

    private final TransactionMapper transactionMapper = new TransactionMapper();

    @Test
    @DisplayName("given an amount, a fee, a currency, an expiry and a token, when mapping the offer, then total is"
            + " their sum, the currency, expiresAt in UTC and the token as is")
    void mapsInitOffer() {
        // when
        TransactionInitResponseDto offer = transactionMapper.toInitResponse(new BigDecimal("100.00"),
                new BigDecimal("1.00"), "UAH", Instant.parse("2026-10-29T12:05:00Z"), "payload.signature");

        // then
        assertThat(offer.getAmount()).isEqualByComparingTo("100.00");
        assertThat(offer.getFee()).isEqualByComparingTo("1.00");
        assertThat(offer.getTotal()).isEqualByComparingTo("101.00");
        assertThat(offer.getCurrencyCode()).isEqualTo("UAH");
        assertThat(offer.getExpiresAt()).isEqualTo(OffsetDateTime.of(2026, 10, 29, 12, 5, 0, 0, ZoneOffset.UTC));
        assertThat(offer.getOfferToken()).isEqualTo("payload.signature");
        assertThat(offer.getRate()).isNull();
        assertThat(offer.getTargetAmount()).isNull();
    }

    @Test
    @DisplayName("given 150.00 UAH, fee 0.75, rate 0.01994710 and 2.99 EUR, when mapping the transfer offer, then total"
            + " 150.75, the rate and targetAmount as is")
    void mapsTransferInitOffer() {
        // when
        TransactionInitResponseDto offer = transactionMapper.toTransferInitResponse(new BigDecimal("150.00"),
                new BigDecimal("0.75"), new BigDecimal("0.01994710"), new BigDecimal("2.99"),
                "UAH", Instant.parse("2026-10-29T12:05:00Z"), "payload.signature");

        // then
        assertThat(offer.getAmount()).isEqualByComparingTo("150.00");
        assertThat(offer.getFee()).isEqualByComparingTo("0.75");
        assertThat(offer.getTotal()).isEqualByComparingTo("150.75");
        assertThat(offer.getRate()).isEqualByComparingTo("0.01994710");
        assertThat(offer.getTargetAmount()).isEqualByComparingTo("2.99");
        assertThat(offer.getExpiresAt()).isEqualTo(OffsetDateTime.of(2026, 10, 29, 12, 5, 0, 0, ZoneOffset.UTC));
        assertThat(offer.getOfferToken()).isEqualTo("payload.signature");
    }

    @Test
    @DisplayName("given a PENDING transaction, when mapping the confirm answer, then its id and PENDING")
    void mapsConfirmAnswer() {
        // when
        TransactionConfirmResponseDto answer = transactionMapper.toConfirmResponse(TRANSACTION_UID, TransactionStatus.PENDING);

        // then
        assertThat(answer.getTransactionId()).isEqualTo(TRANSACTION_UID);
        assertThat(answer.getStatus()).isEqualTo(TransactionStatusDto.PENDING);
    }

    @Test
    @DisplayName("given a deposit confirmed with a key, when mapping the confirm answer, then the key, the amount for the"
            + " provider and the currency, the method and the country from the offer")
    void mapsPaymentConfirmAnswer() {
        // given
        UUID paymentKey = UUID.fromString("0b6f4d2e-1c3a-4e5f-8a9b-0c1d2e3f4a5b");
        UUID card = UUID.fromString("00000000-0000-0000-0000-000000000002");
        OfferTerms terms = new OfferTerms(UUID.randomUUID(), USER_UID, TransactionPaymentType.DEPOSIT, WALLET_UID,
                null, new BigDecimal("100.00"), new BigDecimal("2.50"), null, null, "UAH", card, "UKR",
                Instant.parse("2026-10-29T12:05:00Z"), null);

        // when
        TransactionConfirmResponseDto answer = transactionMapper.toPaymentConfirmResponse(TRANSACTION_UID,
                TransactionStatus.PENDING, paymentKey, new BigDecimal("102.50"), terms);

        // then
        assertThat(answer.getTransactionId()).isEqualTo(TRANSACTION_UID);
        assertThat(answer.getPaymentKey()).isEqualTo(paymentKey);
        assertThat(answer.getAmount()).isEqualByComparingTo("102.50");
        assertThat(answer.getCurrencyCode()).isEqualTo("UAH");
        assertThat(answer.getPaymentMethodId()).isEqualTo(card);
        assertThat(answer.getCountry()).isEqualTo("UKR");
    }

    @Test
    @DisplayName("given a failed withdrawal, when mapping its status, then the contract's lowercase type and createdAt in UTC")
    void mapsStatus() {
        // given
        TransactionEntity transaction = new TransactionEntity();
        transaction.setUid(TRANSACTION_UID);
        transaction.setType(TransactionPaymentType.WITHDRAWAL);
        transaction.setStatus(TransactionStatus.FAILED);
        transaction.setWalletUid(WALLET_UID);
        transaction.setAmount(new BigDecimal("100.00"));
        transaction.setFee(new BigDecimal("1.00"));
        transaction.setFailureReason("Declined by the provider");
        transaction.setCreatedAt(Instant.parse("2026-10-25T12:00:00Z"));

        // when
        TransactionStatusResponseDto status = transactionMapper.toStatusResponse(transaction);

        // then
        assertThat(status.getTransactionId()).isEqualTo(TRANSACTION_UID);
        assertThat(status.getType()).isEqualTo(TransactionTypeDto.WITHDRAWAL);
        assertThat(status.getType().getValue()).isEqualTo("withdrawal");
        assertThat(status.getStatus()).isEqualTo(TransactionStatusDto.FAILED);
        assertThat(status.getWalletUid()).isEqualTo(WALLET_UID);
        assertThat(status.getTargetWalletUid()).isNull();
        assertThat(status.getAmount()).isEqualByComparingTo("100.00");
        assertThat(status.getFee()).isEqualByComparingTo("1.00");
        assertThat(status.getRate()).isNull();
        assertThat(status.getTargetAmount()).isNull();
        assertThat(status.getFailureReason()).isEqualTo("Declined by the provider");
        assertThat(status.getCreatedAt()).isEqualTo(OffsetDateTime.of(2026, 10, 25, 12, 0, 0, 0, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("given a completed transfer between currencies, when mapping its status, then the target wallet,"
            + " the rate and targetAmount")
    void mapsConversionStatus() {
        // given
        UUID targetWalletUid = UUID.fromString("7e6d5c4b-3a29-4180-9f8e-7d6c5b4a3928");
        TransactionEntity transaction = new TransactionEntity();
        transaction.setUid(TRANSACTION_UID);
        transaction.setType(TransactionPaymentType.TRANSFER);
        transaction.setStatus(TransactionStatus.COMPLETED);
        transaction.setWalletUid(WALLET_UID);
        transaction.setTargetWalletUid(targetWalletUid);
        transaction.setAmount(new BigDecimal("150.00"));
        transaction.setFee(new BigDecimal("0.75"));
        transaction.setRate(new BigDecimal("0.01994710"));
        transaction.setTargetAmount(new BigDecimal("2.99"));
        transaction.setCreatedAt(Instant.parse("2026-10-25T12:00:00Z"));

        // when
        TransactionStatusResponseDto status = transactionMapper.toStatusResponse(transaction);

        // then
        assertThat(status.getType()).isEqualTo(TransactionTypeDto.TRANSFER);
        assertThat(status.getTargetWalletUid()).isEqualTo(targetWalletUid);
        assertThat(status.getAmount()).isEqualByComparingTo("150.00");
        assertThat(status.getFee()).isEqualByComparingTo("0.75");
        assertThat(status.getRate()).isEqualByComparingTo("0.01994710");
        assertThat(status.getTargetAmount()).isEqualByComparingTo("2.99");
    }

    @Test
    @DisplayName("given the search filters, when mapping to the entity's terms, then each is converted")
    void mapsFilters() {
        // when / then
        assertThat(transactionMapper.toPaymentType(TransactionTypeDto.TRANSFER)).isEqualTo(TransactionPaymentType.TRANSFER);
        assertThat(transactionMapper.toTransactionStatus(TransactionStatusDto.PENDING)).isEqualTo(TransactionStatus.PENDING);
        assertThat(transactionMapper.toInstant(OffsetDateTime.parse("2026-10-25T15:00:00+03:00")))
                .isEqualTo(Instant.parse("2026-10-25T12:00:00Z"));
    }

    @Test
    @DisplayName("given filters not set, when mapping, then they stay null: no condition on them")
    void keepsMissingFiltersNull() {
        // when / then
        assertThat(transactionMapper.toPaymentType(null)).isNull();
        assertThat(transactionMapper.toTransactionStatus(null)).isNull();
        assertThat(transactionMapper.toInstant(null)).isNull();
    }
}
