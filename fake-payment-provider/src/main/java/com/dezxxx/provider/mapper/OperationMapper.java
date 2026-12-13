package com.dezxxx.provider.mapper;

import com.dezxxx.provider.api.model.PayoutDto;
import com.dezxxx.provider.api.model.StatusDto;
import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.WebhookNotificationDto;
import com.dezxxx.provider.entity.Operation;
import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.Payout;
import com.dezxxx.provider.entity.Transaction;
import com.dezxxx.provider.entity.Webhook;
import com.dezxxx.provider.entity.WebhookEventType;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class OperationMapper {

    private final ObjectMapper objectMapper;

    public TransactionDto toTransactionDto(Transaction transaction) {
        return new TransactionDto()
                .id(transaction.getUid())
                .merchantId(transaction.getMerchant().getLogin())
                .amount(transaction.getAmount())
                .currency(transaction.getCurrency())
                .method(TransactionDto.MethodEnum.fromValue(transaction.getMethod().name()))
                .status(StatusDto.fromValue(transaction.getStatus().name()))
                .createdAt(utc(transaction.getCreatedAt()))
                .updatedAt(utc(transaction.getUpdatedAt()))
                .description(transaction.getDescription())
                .externalId(transaction.getExternalId());
    }

    public PayoutDto toPayoutDto(Payout payout) {
        return new PayoutDto()
                .id(payout.getUid())
                .merchantId(payout.getMerchant().getLogin())
                .amount(payout.getAmount())
                .currency(payout.getCurrency())
                .status(StatusDto.fromValue(payout.getStatus().name()))
                .createdAt(utc(payout.getCreatedAt()))
                .updatedAt(utc(payout.getUpdatedAt()))
                .externalId(payout.getExternalId());
    }

    public String toOutboundPayload(Webhook webhook, Operation operation, OperationStatus status, String reason,
                                    Instant occurredAt) {
        WebhookNotificationDto notification = new WebhookNotificationDto()
                .eventId(webhook.getEventId())
                .type(notificationType(webhook.getEventType()))
                .id(operation.getUid())
                .externalId(operation.getExternalId())
                .status(WebhookNotificationDto.StatusEnum.fromValue(status.name()))
                .reason(reason)
                .occurredAt(utc(occurredAt));
        return toJson(notification);
    }

    private static WebhookNotificationDto.TypeEnum notificationType(WebhookEventType type) {
        return switch (type) {
            case TRANSACTION -> WebhookNotificationDto.TypeEnum.PAYMENT;
            case PAYOUT -> WebhookNotificationDto.TypeEnum.PAYOUT;
        };
    }

    public String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    public String metadataToJson(Map<String, String> metadata) {
        return metadata == null ? null : toJson(metadata);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
