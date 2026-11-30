package com.dezxxx.webhook.rest;

import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.InvalidWebhookException;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.security.WebhookSignatureFilter;
import jakarta.validation.Valid;
import java.util.Map;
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
        requireOurIds(update);
        fakePaymentProviderAdapter.applyTransactionOutcome(webhookId, update);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/webhook/payout")
    public ResponseEntity<Void> receivePayoutOutcome(
            @RequestAttribute(WebhookSignatureFilter.WEBHOOK_ID) Long webhookId,
            @Valid @RequestBody StatusUpdateDto update) {
        requireOurIds(update);
        fakePaymentProviderAdapter.applyPayoutOutcome(webhookId, update);
        return ResponseEntity.ok().build();
    }

    // externalId is our transactionId and metadata.userId our user; without them the event cannot be built
    private static void requireOurIds(StatusUpdateDto update) {
        Map<String, String> metadata = update.getMetadata();
        if (!isUuid(update.getExternalId())) {
            throw new InvalidWebhookException("externalId: must be a transaction id");
        }
        if (metadata == null || !isUuid(metadata.get(FakePaymentProviderMapper.USER_ID))) {
            throw new InvalidWebhookException("metadata.userId: must be a user id");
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
