package com.dezxxx.webhook.adapter;

import com.dezxxx.provider.client.model.WebhookNotificationDto;
import com.dezxxx.webhook.entity.ProviderCallback;
import com.dezxxx.webhook.entity.UnknownCallbackCause;
import com.dezxxx.webhook.exception.CallbackNotUnderstoodException;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.ObjectMapper;

// the only place that knows the provider's notification format; unknown fields are ignored
@Component
@RequiredArgsConstructor
public class FakePaymentProviderAdapter {

    public static final String PROVIDER = "fake-payment-provider";

    private final ObjectMapper objectMapper;

    public ProviderCallback parse(byte[] body) {
        WebhookNotificationDto notification = readNotification(body);
        requireFields(notification);
        ProviderCallback callback = new ProviderCallback();
        callback.setProvider(PROVIDER);
        callback.setProviderEventId(notification.getEventId());
        callback.setType(notification.getType().getValue());
        callback.setProviderPaymentId(notification.getId());
        callback.setPaymentKey(paymentKeyOf(notification.getExternalId()));
        callback.setStatus(notification.getStatus().getValue());
        callback.setReason(notification.getReason());
        callback.setOccurredAt(notification.getOccurredAt().toInstant());
        return callback;
    }

    // not JSON at all is MALFORMED_JSON; JSON with a value of the wrong kind (not a UUID, an unknown enum) is UNKNOWN_VALUE
    private WebhookNotificationDto readNotification(byte[] body) {
        try {
            return objectMapper.readValue(body, WebhookNotificationDto.class);
        } catch (StreamReadException ex) {
            throw new CallbackNotUnderstoodException(UnknownCallbackCause.MALFORMED_JSON, ex.getOriginalMessage());
        } catch (JacksonException ex) {
            throw new CallbackNotUnderstoodException(UnknownCallbackCause.UNKNOWN_VALUE, ex.getOriginalMessage());
        }
    }

    private static void requireFields(WebhookNotificationDto notification) {
        if (notification == null || notification.getEventId() == null || notification.getType() == null
                || notification.getId() == null || notification.getExternalId() == null
                || notification.getStatus() == null || notification.getOccurredAt() == null) {
            throw new CallbackNotUnderstoodException(UnknownCallbackCause.MISSING_FIELD,
                    "eventId, type, id, externalId, status and occurredAt are required");
        }
    }

    // externalId carries the paymentKey payment-service created the payment with
    private static UUID paymentKeyOf(String externalId) {
        try {
            return UUID.fromString(externalId);
        } catch (IllegalArgumentException ex) {
            throw new CallbackNotUnderstoodException(UnknownCallbackCause.UNKNOWN_VALUE, "externalId is not a payment key");
        }
    }
}
