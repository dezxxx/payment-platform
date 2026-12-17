package com.dezxxx.webhook.unit.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.entity.ProviderCallback;
import com.dezxxx.webhook.entity.UnknownCallbackCause;
import com.dezxxx.webhook.exception.CallbackNotUnderstoodException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("Reading the body of a notification")
class FakePaymentProviderAdapterTest {

    private static final UUID EVENT_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");

    private static final UUID EXTERNAL_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d90");

    private static final UUID TRANSACTION_UID = UUID.fromString("5b1f8a52-1f3c-4c5d-9a0e-6f7b8c9d0e1f");

    private final FakePaymentProviderAdapter adapter = new FakePaymentProviderAdapter(JsonMapper.builder().build());

    @Test
    @DisplayName("Every field is read, an unknown extra field is ignored")
    void parsesNotification() {
        // given
        String body = notification("\"" + TRANSACTION_UID + "\"", "\"PAYMENT\"", "\"FAILED\"")
                .replace("}", ",\"reason\":\"Card declined\",\"newField\":1}");

        // when
        ProviderCallback callback = adapter.parse(bytes(body));

        // then
        assertThat(callback.getProvider()).isEqualTo("fake-payment-provider");
        assertThat(callback.getProviderEventId()).isEqualTo(EVENT_ID);
        assertThat(callback.getType()).isEqualTo("PAYMENT");
        assertThat(callback.getExternalId()).isEqualTo(EXTERNAL_ID);
        assertThat(callback.getTransactionUid()).isEqualTo(TRANSACTION_UID);
        assertThat(callback.getStatus()).isEqualTo("FAILED");
        assertThat(callback.getReason()).isEqualTo("Card declined");
        assertThat(callback.getOccurredAt()).isEqualTo(Instant.parse("2026-12-11T10:00:00Z"));
    }

    @Test
    @DisplayName("A body that is not JSON, or an empty one, is not understood")
    void refusesNotJson() {
        assertCause("", UnknownCallbackCause.MALFORMED_JSON);
        assertCause("{\"eventId\":", UnknownCallbackCause.MALFORMED_JSON);
    }

    @Test
    @DisplayName("A body without a required field is not understood")
    void refusesMissingField() {
        assertCause(notification("\"" + TRANSACTION_UID + "\"", "\"PAYMENT\"", "\"SUCCESS\"")
                .replace(",\"transactionUid\":\"" + TRANSACTION_UID + "\"", ""), UnknownCallbackCause.MISSING_FIELD);
        assertCause("null", UnknownCallbackCause.MISSING_FIELD);
    }

    @Test
    @DisplayName("A body with an unknown value is not understood")
    void refusesUnknownValues() {
        assertCause(notification("\"order-1\"", "\"PAYMENT\"", "\"SUCCESS\""), UnknownCallbackCause.UNKNOWN_VALUE);
        assertCause(notification("\"" + TRANSACTION_UID + "\"", "\"REFUND\"", "\"SUCCESS\""),
                UnknownCallbackCause.UNKNOWN_VALUE);
        assertCause(notification("\"" + TRANSACTION_UID + "\"", "\"PAYMENT\"", "\"PENDING\""),
                UnknownCallbackCause.UNKNOWN_VALUE);
    }

    @Test
    @DisplayName("A transactionUid not in the full UUID format is not understood, Java would add the missing zeros")
    void refusesTransactionUidNotInFullFormat() {
        // given
        String shortGroups = "1-1-1-1-1";
        String shiftedHyphen = "0000001-00001-0001-0001-000000000001";

        // when, then
        assertCause(notification("\"" + shortGroups + "\"", "\"PAYMENT\"", "\"SUCCESS\""),
                UnknownCallbackCause.UNKNOWN_VALUE);
        assertCause(notification("\"" + shiftedHyphen + "\"", "\"PAYMENT\"", "\"SUCCESS\""),
                UnknownCallbackCause.UNKNOWN_VALUE);
    }

    @Test
    @DisplayName("A transactionUid in upper case is the same UUID")
    void acceptsTransactionUidInUpperCase() {
        // given
        String upperCase = TRANSACTION_UID.toString().toUpperCase(Locale.ROOT);

        // when
        ProviderCallback callback = adapter.parse(bytes(
                notification("\"" + upperCase + "\"", "\"PAYMENT\"", "\"SUCCESS\"")));

        // then
        assertThat(callback.getTransactionUid()).isEqualTo(TRANSACTION_UID);
    }

    @Test
    @DisplayName("A reason the database cannot hold is not understood")
    void refusesReasonTheDatabaseCannotHold() {
        assertThat(adapter.parse(bytes(failedWith("x".repeat(255)))).getReason()).hasSize(255);
        assertThat(adapter.parse(bytes(failedWith("\uD83D\uDCB3".repeat(255)))).getReason()).hasSize(510);
        assertCause(failedWith("x".repeat(256)), UnknownCallbackCause.UNKNOWN_VALUE);
        assertCause(failedWith("declined\\u0000"), UnknownCallbackCause.UNKNOWN_VALUE);
    }

    private static String failedWith(String reason) {
        return notification("\"" + TRANSACTION_UID + "\"", "\"PAYMENT\"", "\"FAILED\"")
                .replace("}", ",\"reason\":\"" + reason + "\"}");
    }

    private void assertCause(String body, UnknownCallbackCause cause) {
        assertThatThrownBy(() -> adapter.parse(bytes(body)))
                .isInstanceOfSatisfying(CallbackNotUnderstoodException.class,
                        ex -> assertThat(ex.getCallbackCause()).isEqualTo(cause));
    }

    private static String notification(String transactionUid, String type, String status) {
        return "{\"eventId\":\"" + EVENT_ID + "\",\"type\":" + type + ",\"uid\":\"" + EXTERNAL_ID
                + "\",\"transactionUid\":" + transactionUid + ",\"status\":" + status
                + ",\"occurredAt\":\"2026-12-11T10:00:00Z\"}";
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }
}
