package com.dezxxx.provider.unit.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dezxxx.provider.config.PaymentMethodProperties;
import com.dezxxx.provider.config.PaymentMethodProperties.MethodRule;
import com.dezxxx.provider.entity.PaymentMethod;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.simulator.PaymentMethodRules;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PaymentMethodRules: limit and delay of each method from provider.methods")
class PaymentMethodRulesTest {

    // not the application.yml numbers: the rules must come from the configuration, not from the code
    private final PaymentMethodRules rules = new PaymentMethodRules(new PaymentMethodProperties(Map.of(
            PaymentMethod.CARD, new MethodRule(new BigDecimal("250.5"), Duration.ofSeconds(7)),
            PaymentMethod.BANK_TRANSFER, new MethodRule(new BigDecimal("5000"), Duration.ofMinutes(2)))));

    @Test
    @DisplayName("given the card limit 250.5, when the amount is exactly 250.50, then it passes")
    void acceptsAmountAtLimit() {
        // when, then
        assertThatCode(() -> rules.checkWithinLimit(PaymentMethod.CARD, new BigDecimal("250.50")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("given the card limit 250.5, when the amount is 250.51, then LIMIT_EXCEEDED with the limit in two decimals")
    void refusesAmountOverLimit() {
        // when, then
        assertThatThrownBy(() -> rules.checkWithinLimit(PaymentMethod.CARD, new BigDecimal("250.51")))
                .isInstanceOfSatisfying(ProviderException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.LIMIT_EXCEEDED))
                .hasMessage("Transfer limit for CARD is 250.50");
    }

    @Test
    @DisplayName("given two methods, when checking 1000, then the card refuses and the bank transfer passes: each method has its own limit")
    void appliesLimitOfItsOwnMethod() {
        // given
        BigDecimal amount = new BigDecimal("1000");

        // when, then
        assertThatThrownBy(() -> rules.checkWithinLimit(PaymentMethod.CARD, amount))
                .isInstanceOf(ProviderException.class);
        assertThatCode(() -> rules.checkWithinLimit(PaymentMethod.BANK_TRANSFER, amount)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("given configured delays, when asking each method, then its own delay; payouts go by bank transfer")
    void returnsDelayOfMethod() {
        // when, then
        assertThat(rules.delayOf(PaymentMethod.CARD)).isEqualTo(Duration.ofSeconds(7));
        assertThat(rules.delayOf(PaymentMethod.BANK_TRANSFER)).isEqualTo(Duration.ofMinutes(2));
        assertThat(PaymentMethodRules.PAYOUT_METHOD).isEqualTo(PaymentMethod.BANK_TRANSFER);
    }

    @Test
    @DisplayName("given provider.methods without BANK_TRANSFER, when the rules are created, then the start fails naming the method")
    void requiresRuleForEveryMethod() {
        // given
        PaymentMethodProperties onlyCard = new PaymentMethodProperties(Map.of(
                PaymentMethod.CARD, new MethodRule(BigDecimal.TEN, Duration.ofSeconds(1))));

        // when, then
        assertThatThrownBy(() -> new PaymentMethodRules(onlyCard))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BANK_TRANSFER");
    }
}
