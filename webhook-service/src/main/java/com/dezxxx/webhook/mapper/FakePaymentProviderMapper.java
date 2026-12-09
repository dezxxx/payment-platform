package com.dezxxx.webhook.mapper;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;

// externalId is the paymentKey payment-service created the operation with; id is the provider's own operation id
@Component
public class FakePaymentProviderMapper {

    public PaymentStatusUpdated toPaymentStatusUpdated(StatusUpdateDto update) {
        return PaymentStatusUpdated.newBuilder()
                .setEventId(UUID.randomUUID())
                .setPaymentKey(paymentKeyOf(update))
                .setProviderPaymentId(update.getId())
                .setStatus(update.getStatus() == StatusUpdateDto.StatusEnum.SUCCESS
                        ? PaymentOutcome.SUCCESS
                        : PaymentOutcome.FAILED)
                .setReason(update.getReason())
                .setOccurredAt(Instant.now())
                .build();
    }

    public UUID paymentKeyOf(StatusUpdateDto update) {
        return UUID.fromString(update.getExternalId());
    }
}
