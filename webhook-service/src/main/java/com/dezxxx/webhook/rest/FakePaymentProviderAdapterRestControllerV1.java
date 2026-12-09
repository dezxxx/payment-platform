package com.dezxxx.webhook.rest;

import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.InvalidWebhookException;
import com.dezxxx.webhook.security.WebhookSignatureFilter;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// the signature is already checked by WebhookSignatureFilter; 200 goes back only after Kafka confirmed the event
@RestController
@RequiredArgsConstructor
public class FakePaymentProviderAdapterRestControllerV1 {

    private final FakePaymentProviderAdapter fakePaymentProviderAdapter;

    @PostMapping("/webhook/transaction")
    public ResponseEntity<Void> receiveTransactionOutcome(
            @RequestAttribute(WebhookSignatureFilter.WEBHOOK_ID) Long webhookId,
            @Valid @RequestBody StatusUpdateDto update) {
        requirePaymentKey(update);
        fakePaymentProviderAdapter.publishTransactionOutcome(webhookId, update);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/webhook/payout")
    public ResponseEntity<Void> receivePayoutOutcome(
            @RequestAttribute(WebhookSignatureFilter.WEBHOOK_ID) Long webhookId,
            @Valid @RequestBody StatusUpdateDto update) {
        requirePaymentKey(update);
        fakePaymentProviderAdapter.publishPayoutOutcome(webhookId, update);
        return ResponseEntity.ok().build();
    }

    // externalId is the paymentKey: without it the event cannot be built
    private static void requirePaymentKey(StatusUpdateDto update) {
        if (!isUuid(update.getExternalId())) {
            throw new InvalidWebhookException("externalId: must be a payment key");
        }
    }

    private static boolean isUuid(String value) {
        if (value == null) {
            return false;
        }
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
