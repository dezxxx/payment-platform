package com.dezxxx.provider.mapper;

import com.dezxxx.provider.api.model.PayoutDto;
import com.dezxxx.provider.api.model.StatusDto;
import com.dezxxx.provider.api.model.StatusUpdateDto;
import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.entity.Operation;
import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.Payout;
import com.dezxxx.provider.entity.Transaction;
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

    public String toOutboundPayload(Operation operation, OperationStatus status, String reason) {
        StatusUpdateDto update = new StatusUpdateDto()
                .id(operation.getUid())
                .status(StatusUpdateDto.StatusEnum.fromValue(status.name()))
                .reason(reason)
                .externalId(operation.getExternalId())
                .metadata(operation.getMetadata());
        return toJson(update);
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
