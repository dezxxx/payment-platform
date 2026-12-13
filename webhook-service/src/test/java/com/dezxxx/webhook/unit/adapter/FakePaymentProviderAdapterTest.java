package com.dezxxx.webhook.unit.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.entity.ProviderCallback;
import com.dezxxx.webhook.entity.UnknownCallbackCause;
import com.dezxxx.webhook.exception.CallbackNotUnderstoodException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("FakePaymentProviderAdapter: the provider's bytes become our callback, or the cause they are not understood")
class FakePaymentProviderAdapterTest {

    private static final UUID EVENT_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");

    private static final UUID PROVIDER_PAYMENT_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d90");

    private static final UUID PAYMENT_KEY = UUID.fromString("5b1f8a52-1f3c-4c5d-9a0e-6f7b8c9d0e1f");

    private final FakePaymentProviderAdapter adapter = new FakePaymentProviderAdapter(JsonMapper.builder().build());

    @Test
    @DisplayName("given a full notification with an unknown extra field, when parsing, then every field lands in the callback and the extra one is ignored")
    void parsesNotification() {
        // given
        String body = notification("\"" + PAYMENT_KEY + "\"", "\"PAYMENT\"", "\"FAILED\"")
                .replace("}", ",\"reason\":\"Card declined\",\"newField\":1}");

        // when
        ProviderCallback callback = adapter.parse(bytes(body));

        // then
        assertThat(callback.getProvider()).isEqualTo("fake-payment-provider");
        assertThat(callback.getProviderEventId()).isEqualTo(EVENT_ID);
        assertThat(callback.getType()).isEqualTo("PAYMENT");
        assertThat(callback.getProviderPaymentId()).isEqualTo(PROVIDER_PAYMENT_ID);
        assertThat(callback.getPaymentKey()).isEqualTo(PAYMENT_KEY);
        assertThat(callback.getStatus()).isEqualTo("FAILED");
        assertThat(callback.getReason()).isEqualTo("Card declined");
        assertThat(callback.getOccurredAt()).isEqualTo(Instant.parse("2026-12-11T10:00:00Z"));
    }

    @Test
    @DisplayName("given bytes that are not JSON, when parsing, then MALFORMED_JSON")
    void refusesNotJson() {
        assertCause("{\"eventId\":", UnknownCallbackCause.MALFORMED_JSON);
    }

    @Test
    @DisplayName("given a notification without externalId, or the JSON null, when parsing, then MISSING_FIELD")
    void refusesMissingField() {
        assertCause(notification("\"" + PAYMENT_KEY + "\"", "\"PAYMENT\"", "\"SUCCESS\"")
                .replace(",\"externalId\":\"" + PAYMENT_KEY + "\"", ""), UnknownCallbackCause.MISSING_FIELD);
        assertCause("null", UnknownCallbackCause.MISSING_FIELD);
    }

    @Test
    @DisplayName("given externalId not a UUID, type REFUND or status PENDING, when parsing, then UNKNOWN_VALUE")
    void refusesUnknownValues() {
        assertCause(notification("\"order-1\"", "\"PAYMENT\"", "\"SUCCESS\""), UnknownCallbackCause.UNKNOWN_VALUE);
        assertCause(notification("\"" + PAYMENT_KEY + "\"", "\"REFUND\"", "\"SUCCESS\""),
                UnknownCallbackCause.UNKNOWN_VALUE);
        assertCause(notification("\"" + PAYMENT_KEY + "\"", "\"PAYMENT\"", "\"PENDING\""),
                UnknownCallbackCause.UNKNOWN_VALUE);
    }

    private void assertCause(String body, UnknownCallbackCause cause) {
        assertThatThrownBy(() -> adapter.parse(bytes(body)))
                .isInstanceOfSatisfying(CallbackNotUnderstoodException.class,
                        ex -> assertThat(ex.getCallbackCause()).isEqualTo(cause));
    }

    private static String notification(String externalId, String type, String status) {
        return "{\"eventId\":\"" + EVENT_ID + "\",\"type\":" + type + ",\"id\":\"" + PROVIDER_PAYMENT_ID
                + "\",\"externalId\":" + externalId + ",\"status\":" + status
                + ",\"occurredAt\":\"2026-12-11T10:00:00Z\"}";
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }
}
