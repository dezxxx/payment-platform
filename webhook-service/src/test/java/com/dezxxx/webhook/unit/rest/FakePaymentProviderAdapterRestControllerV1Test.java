package com.dezxxx.webhook.unit.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.InvalidWebhookException;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.rest.FakePaymentProviderAdapterRestControllerV1;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
@DisplayName("FakePaymentProviderAdapterRestControllerV1: a webhook without our ids never reaches Kafka")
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
    @DisplayName("given a transaction webhook with both ids, when receiving it, then 200 after the adapter applied it")
    void appliesTransactionWebhook() {
        // given
        StatusUpdateDto update = webhook(UUID.randomUUID().toString(), Map.of(FakePaymentProviderMapper.USER_ID,
                UUID.randomUUID().toString()));

        // when
        ResponseEntity<Void> response = controller.receiveTransactionOutcome(WEBHOOK_ID, update);

        // then
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(adapter).applyTransactionOutcome(WEBHOOK_ID, update);
    }

    @Test
    @DisplayName("given a payout webhook with both ids, when receiving it, then 200 after the adapter applied it")
    void appliesPayoutWebhook() {
        // given
        StatusUpdateDto update = webhook(UUID.randomUUID().toString(), Map.of(FakePaymentProviderMapper.USER_ID,
                UUID.randomUUID().toString()));

        // when
        ResponseEntity<Void> response = controller.receivePayoutOutcome(WEBHOOK_ID, update);

        // then
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(adapter).applyPayoutOutcome(WEBHOOK_ID, update);
    }

    @Test
    @DisplayName("given externalId that is not a UUID, when receiving, then InvalidWebhookException naming externalId")
    void refusesForeignExternalId() {
        // given
        StatusUpdateDto update = webhook("order-42", Map.of(FakePaymentProviderMapper.USER_ID,
                UUID.randomUUID().toString()));

        // when, then
        assertThatThrownBy(() -> controller.receiveTransactionOutcome(WEBHOOK_ID, update))
                .isInstanceOf(InvalidWebhookException.class)
                .hasMessageStartingWith("externalId");
        verifyNoInteractions(adapter);
    }

    @Test
    @DisplayName("given no metadata, when receiving, then InvalidWebhookException naming metadata.userId")
    void refusesMissingMetadata() {
        // given
        StatusUpdateDto update = webhook(UUID.randomUUID().toString(), null);

        // when, then
        assertThatThrownBy(() -> controller.receivePayoutOutcome(WEBHOOK_ID, update))
                .isInstanceOf(InvalidWebhookException.class)
                .hasMessageStartingWith("metadata.userId");
        verifyNoInteractions(adapter);
    }

    @Test
    @DisplayName("given userId that is not a UUID, when receiving, then InvalidWebhookException")
    void refusesBrokenUserId() {
        // given
        StatusUpdateDto update = webhook(UUID.randomUUID().toString(), Map.of(FakePaymentProviderMapper.USER_ID, "bob"));

        // when, then
        assertThatThrownBy(() -> controller.receiveTransactionOutcome(WEBHOOK_ID, update))
                .isInstanceOf(InvalidWebhookException.class);
        verifyNoInteractions(adapter);
    }

    @Test
    @DisplayName("given no externalId, when receiving, then InvalidWebhookException")
    void refusesMissingExternalId() {
        // given
        StatusUpdateDto update = webhook(null, Map.of(FakePaymentProviderMapper.USER_ID, UUID.randomUUID().toString()));

        // when, then
        assertThatThrownBy(() -> controller.receiveTransactionOutcome(WEBHOOK_ID, update))
                .isInstanceOf(InvalidWebhookException.class);
        verifyNoInteractions(adapter);
    }

    private static StatusUpdateDto webhook(String externalId, Map<String, String> metadata) {
        return new StatusUpdateDto(UUID.randomUUID(), StatusUpdateDto.StatusEnum.SUCCESS)
                .externalId(externalId)
                .metadata(metadata);
    }
}
