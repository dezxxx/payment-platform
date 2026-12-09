package com.dezxxx.payment.integration;

import com.dezxxx.payment.integration.support.IntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Payment methods: the seeded catalogue read through the API, the country rule wins")
class PaymentMethodsIT extends IntegrationTest {

    private static final String METHODS = "/api/v1/payment-methods?currency={currency}&country={country}";

    @Test
    @DisplayName("given UAH and UKR, when listing methods, then BANK_TRANSFER and CARD by code, CARD with the UKR limit 5000.00")
    void countryRuleWins() {
        // when, then
        client.get().uri(METHODS, "UAH", "UKR")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(2)
                .jsonPath("$[0].code").isEqualTo("BANK_TRANSFER")
                .jsonPath("$[0].minAmount").isEqualTo(100.0)
                .jsonPath("$[1].code").isEqualTo("CARD")
                .jsonPath("$[1].maxAmount").isEqualTo(5000.0);
    }

    @Test
    @DisplayName("given USD and DEU with no country rules, when listing methods, then the rules for every country apply")
    void ruleForEveryCountryApplies() {
        // when, then
        client.get().uri(METHODS, "USD", "DEU")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(2)
                .jsonPath("$[0].code").isEqualTo("BANK_TRANSFER")
                .jsonPath("$[0].minAmount").isEqualTo(10.0)
                .jsonPath("$[1].code").isEqualTo("CARD")
                .jsonPath("$[1].maxAmount").isEqualTo(10000.0);
    }

    @Test
    @DisplayName("given a currency with no rules, when listing methods, then 200 with an empty list")
    void noRulesNoMethods() {
        // when, then
        client.get().uri(METHODS, "ILS", "ISR")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(0);
    }
}
