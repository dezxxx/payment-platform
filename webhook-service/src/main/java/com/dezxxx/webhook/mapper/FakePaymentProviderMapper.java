package com.dezxxx.webhook.mapper;

import com.dezxxx.provider.client.model.ErrorResponseDto;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.transaction.event.DepositCompleted;
import com.dezxxx.transaction.event.DepositFailed;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.WithdrawalCompleted;
import com.dezxxx.transaction.event.WithdrawalFailed;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.config.BankProperties;
import com.dezxxx.webhook.config.NotificationProperties;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

// externalId carries our transactionId to the bank and back, metadata carries the userId
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(NotificationProperties.class)
public class FakePaymentProviderMapper {

    public static final String USER_ID = "userId";
    static final String NO_REASON_FROM_BANK = "The bank gave no reason";
    static final String IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";

    // failure_reason is VARCHAR(256) in transaction-service: a longer text would fail its UPDATE
    private static final int FAILURE_REASON_MAX_LENGTH = 256;

    private final BankProperties bankProperties;
    private final NotificationProperties notificationProperties;

    public TransactionRequestDto toTransactionRequest(DepositRequested event) {
        return new TransactionRequestDto(event.getTotal(), event.getCurrency(), bankProperties.depositMethod(),
                event.getTransactionId().toString(), notificationProperties.transactionUrl())
                .metadata(userMetadata(event.getUserId()));
    }

    public PayoutRequestDto toPayoutRequest(WithdrawalRequested event) {
        return new PayoutRequestDto(event.getAmount(), event.getCurrency(),
                event.getTransactionId().toString(), notificationProperties.payoutUrl())
                .metadata(userMetadata(event.getUserId()));
    }

    public DepositCompleted toDepositCompleted(StatusUpdateDto update) {
        return new DepositCompleted(transactionIdOf(update), userIdOf(update));
    }

    public DepositFailed toDepositFailed(StatusUpdateDto update) {
        return new DepositFailed(transactionIdOf(update), userIdOf(update), failedReasonOf(update));
    }

    public DepositFailed toDepositFailed(DepositRequested event, String reason) {
        return new DepositFailed(event.getTransactionId(), event.getUserId(), limitedReason(reason));
    }

    public WithdrawalCompleted toWithdrawalCompleted(StatusUpdateDto update) {
        return new WithdrawalCompleted(transactionIdOf(update), userIdOf(update));
    }

    public WithdrawalFailed toWithdrawalFailed(StatusUpdateDto update) {
        return new WithdrawalFailed(transactionIdOf(update), userIdOf(update), failedReasonOf(update));
    }

    public WithdrawalFailed toWithdrawalFailed(WithdrawalRequested event, String reason) {
        return new WithdrawalFailed(event.getTransactionId(), event.getUserId(), limitedReason(reason));
    }

    public String toRefusalReason(HttpClientErrorException ex) {
        ErrorResponseDto error = errorOf(ex);
        return error == null ? NO_REASON_FROM_BANK : error.getError() + ": " + error.getMessage();
    }

    public boolean isIdempotencyConflict(HttpClientErrorException ex) {
        ErrorResponseDto error = errorOf(ex);
        return error != null && IDEMPOTENCY_CONFLICT.equals(error.getError());
    }

    public UUID transactionIdOf(StatusUpdateDto update) {
        return UUID.fromString(update.getExternalId());
    }

    private static ErrorResponseDto errorOf(HttpClientErrorException ex) {
        return ex.getResponseBodyAs(ErrorResponseDto.class);
    }

    private static Map<String, String> userMetadata(UUID userId) {
        return Map.of(USER_ID, userId.toString());
    }

    private static UUID userIdOf(StatusUpdateDto update) {
        return UUID.fromString(update.getMetadata().get(USER_ID));
    }

    private static String failedReasonOf(StatusUpdateDto update) {
        return limitedReason(Objects.requireNonNullElse(update.getReason(), NO_REASON_FROM_BANK));
    }

    private static String limitedReason(String reason) {
        return reason.length() > FAILURE_REASON_MAX_LENGTH ? reason.substring(0, FAILURE_REASON_MAX_LENGTH) : reason;
    }
}
