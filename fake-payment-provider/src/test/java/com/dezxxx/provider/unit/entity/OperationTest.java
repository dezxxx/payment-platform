package com.dezxxx.provider.unit.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.entity.Operation;
import com.dezxxx.provider.entity.Payout;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Operation.hasSameTerms: is a repeat with the same transactionUid the same request")
class OperationTest {

    private static final String URL = "http://merchant/webhook";

    private Operation stored;

    @BeforeEach
    void storedOperation() {
        stored = new Payout();
        stored.setAmount(new BigDecimal("500.00"));
        stored.setCurrency("USD");
        stored.setNotificationUrl(URL);
        stored.setMetadata(Map.of("userId", "u-1"));
    }

    @Test
    @DisplayName("given the same terms, when comparing, then true")
    void acceptsSameTerms() {
        // when, then
        assertThat(stored.hasSameTerms(new BigDecimal("500.00"), "USD", URL, Map.of("userId", "u-1"))).isTrue();
    }

    @Test
    @DisplayName("given 500 against the stored 500.00, when comparing, then true: the same amount written differently")
    void comparesAmountByValue() {
        // when, then
        assertThat(stored.hasSameTerms(new BigDecimal("500"), "USD", URL, Map.of("userId", "u-1"))).isTrue();
    }

    @Test
    @DisplayName("given another amount, currency, address or metadata, when comparing, then false")
    void refusesOtherTerms() {
        // when, then
        assertThat(stored.hasSameTerms(new BigDecimal("500.01"), "USD", URL, Map.of("userId", "u-1"))).isFalse();
        assertThat(stored.hasSameTerms(new BigDecimal("500.00"), "EUR", URL, Map.of("userId", "u-1"))).isFalse();
        assertThat(stored.hasSameTerms(new BigDecimal("500.00"), "USD", URL + "/2", Map.of("userId", "u-1")))
                .isFalse();
        assertThat(stored.hasSameTerms(new BigDecimal("500.00"), "USD", URL, Map.of("userId", "u-2"))).isFalse();
        assertThat(stored.hasSameTerms(new BigDecimal("500.00"), "USD", URL, null)).isFalse();
    }

    @Test
    @DisplayName("given no stored metadata, when the repeat has none or an empty map, then true: both mean no labels")
    void treatsNullAndEmptyMetadataAlike() {
        // given
        stored.setMetadata(null);

        // when, then
        assertThat(stored.hasSameTerms(new BigDecimal("500.00"), "USD", URL, null)).isTrue();
        assertThat(stored.hasSameTerms(new BigDecimal("500.00"), "USD", URL, Map.of())).isTrue();
    }
}
