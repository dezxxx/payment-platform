package com.dezxxx.webhook.unit.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.InvalidWebhookException;
import com.dezxxx.webhook.rest.FakePaymentProviderAdapterRestControllerV1;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
@DisplayName("FakePaymentProviderAdapterRestControllerV1: a notification without a payment key never reaches Kafka")
class FakePaymentProviderAdapterRestControllerV1Test {

    private static final Long WEBHOOK_ID = 7L;

    @Mock
    private FakePaymentProviderAdapter adapter;

    private FakePaymentProviderAdapterRestControllerV1 controller;

    @BeforeEach
    void setUp() {
        controller = new FakePaymentProviderAdapterRestControllerV1(adapter);
    }

    @Test
    @DisplayName("given a deposit notification with a payment key, when receiving it, then 200 after the adapter published it")
    void publishesTransactionNotification() {
        // given
        StatusUpdateDto update = notification(UUID.randomUUID().toString());

        // when
        ResponseEntity<Void> response = controller.receiveTransactionOutcome(WEBHOOK_ID, update);

        // then
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(adapter).publishTransactionOutcome(WEBHOOK_ID, update);
    }

    @Test
    @DisplayName("given a payout notification with a payment key, when receiving it, then 200 after the adapter published it")
    void publishesPayoutNotification() {
        // given
        StatusUpdateDto update = notification(UUID.randomUUID().toString());

        // when
        ResponseEntity<Void> response = controller.receivePayoutOutcome(WEBHOOK_ID, update);

        // then
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(adapter).publishPayoutOutcome(WEBHOOK_ID, update);
    }

    @Test
    @DisplayName("given externalId that is not a UUID, when receiving, then InvalidWebhookException naming externalId")
    void refusesForeignExternalId() {
        // given
        StatusUpdateDto update = notification("order-42");

        // when, then
        assertThatThrownBy(() -> controller.receiveTransactionOutcome(WEBHOOK_ID, update))
                .isInstanceOf(InvalidWebhookException.class)
                .hasMessageStartingWith("externalId");
        verifyNoInteractions(adapter);
    }

    @Test
    @DisplayName("given no externalId, when receiving, then InvalidWebhookException")
    void refusesMissingExternalId() {
        // given
        StatusUpdateDto update = notification(null);

        // when, then
        assertThatThrownBy(() -> controller.receivePayoutOutcome(WEBHOOK_ID, update))
                .isInstanceOf(InvalidWebhookException.class);
        verifyNoInteractions(adapter);
    }

    private static StatusUpdateDto notification(String externalId) {
        return new StatusUpdateDto(UUID.randomUUID(), StatusUpdateDto.StatusEnum.SUCCESS).externalId(externalId);
    }
}
