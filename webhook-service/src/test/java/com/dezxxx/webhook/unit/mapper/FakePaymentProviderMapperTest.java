package com.dezxxx.webhook.unit.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("FakePaymentProviderMapper: the provider's notification becomes PaymentStatusUpdated")
class FakePaymentProviderMapperTest {

    private static final UUID PAYMENT_KEY = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");
    private static final UUID PROVIDER_OPERATION_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d92");

    private final FakePaymentProviderMapper mapper = new FakePaymentProviderMapper();

    @Test
    @DisplayName("given a SUCCESS notification, when mapping, then SUCCESS with the paymentKey from externalId and the provider's id, no reason")
    void mapsSuccess() {
        // given
        StatusUpdateDto update = new StatusUpdateDto(PROVIDER_OPERATION_ID, StatusUpdateDto.StatusEnum.SUCCESS)
                .externalId(PAYMENT_KEY.toString());

        // when
        PaymentStatusUpdated event = mapper.toPaymentStatusUpdated(update);

        // then
        assertThat(event.getPaymentKey()).isEqualTo(PAYMENT_KEY);
        assertThat(event.getProviderPaymentId()).isEqualTo(PROVIDER_OPERATION_ID);
        assertThat(event.getStatus()).isEqualTo(PaymentOutcome.SUCCESS);
        assertThat(event.getReason()).isNull();
        assertThat(event.getEventId()).isNotNull();
        assertThat(event.getOccurredAt()).isNotNull();
    }

    @Test
    @DisplayName("given a FAILED notification with a reason, when mapping, then FAILED with that reason")
    void mapsFailureWithReason() {
        // given
        StatusUpdateDto update = new StatusUpdateDto(PROVIDER_OPERATION_ID, StatusUpdateDto.StatusEnum.FAILED)
                .externalId(PAYMENT_KEY.toString())
                .reason("INSUFFICIENT_FUNDS");

        // when
        PaymentStatusUpdated event = mapper.toPaymentStatusUpdated(update);

        // then
        assertThat(event.getStatus()).isEqualTo(PaymentOutcome.FAILED);
        assertThat(event.getReason()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    @DisplayName("given the same notification twice, when mapping, then two events with different eventIds")
    void everyEventHasItsOwnId() {
        // given
        StatusUpdateDto update = new StatusUpdateDto(PROVIDER_OPERATION_ID, StatusUpdateDto.StatusEnum.SUCCESS)
                .externalId(PAYMENT_KEY.toString());

        // when
        PaymentStatusUpdated first = mapper.toPaymentStatusUpdated(update);
        PaymentStatusUpdated second = mapper.toPaymentStatusUpdated(update);

        // then
        assertThat(first.getEventId()).isNotEqualTo(second.getEventId());
    }
}
