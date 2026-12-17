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

    // maxLength of reason in the provider's contract, the width of provider_callbacks.reason
    private static final int REASON_MAX_LENGTH = 255;

    private final ObjectMapper objectMapper;

    public ProviderCallback parse(byte[] body) {
        WebhookNotificationDto notification = readNotification(body);
        requireFields(notification);
        requireStorableReason(notification.getReason());
        ProviderCallback callback = new ProviderCallback();
        callback.setProvider(PROVIDER);
        callback.setProviderEventId(notification.getEventId());
        callback.setType(notification.getType().getValue());
        callback.setExternalId(notification.getUid());
        callback.setTransactionUid(parseTransactionUid(notification.getTransactionUid()));
        callback.setStatus(notification.getStatus().getValue());
        callback.setReason(notification.getReason());
        callback.setOccurredAt(notification.getOccurredAt().toInstant());
        return callback;
    }

    // not JSON at all or an empty body is MALFORMED_JSON; JSON with a value of the wrong kind (not a UUID, an unknown enum) is UNKNOWN_VALUE
    private WebhookNotificationDto readNotification(byte[] body) {
        if (body.length == 0) {
            throw new CallbackNotUnderstoodException(UnknownCallbackCause.MALFORMED_JSON, "the body is empty");
        }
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
                || notification.getUid() == null || notification.getTransactionUid() == null
                || notification.getStatus() == null || notification.getOccurredAt() == null) {
            throw new CallbackNotUnderstoodException(UnknownCallbackCause.MISSING_FIELD,
                    "eventId, type, uid, transactionUid, status and occurredAt are required");
        }
    }

    // the database refuses a longer reason and the zero character on every resend: the answer would always be 503.
    // Code points, as both PostgreSQL and the contract count characters
    private static void requireStorableReason(String reason) {
        if (reason == null) {
            return;
        }
        if (reason.codePointCount(0, reason.length()) > REASON_MAX_LENGTH || reason.indexOf('\0') >= 0) {
            throw new CallbackNotUnderstoodException(UnknownCallbackCause.UNKNOWN_VALUE,
                    "reason is longer than " + REASON_MAX_LENGTH + " characters or holds the zero character");
        }
    }

    private static UUID parseTransactionUid(String transactionUid) {
        try {
            UUID parsed = UUID.fromString(transactionUid);
            if (!parsed.toString().equalsIgnoreCase(transactionUid)) {
                throw transactionUidNotUnderstood();
            }
            return parsed;
        } catch (IllegalArgumentException ex) {
            throw transactionUidNotUnderstood();
        }
    }

    private static CallbackNotUnderstoodException transactionUidNotUnderstood() {
        return new CallbackNotUnderstoodException(UnknownCallbackCause.UNKNOWN_VALUE, "transactionUid is not a UUID");
    }
}
