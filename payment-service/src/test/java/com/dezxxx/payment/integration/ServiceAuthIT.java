package com.dezxxx.payment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.payment.integration.support.IntegrationTest;
import com.dezxxx.payment.integration.support.TestTokens;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

@DisplayName("Only a platform service gets in: the service token with the realm role SERVICE")
class ServiceAuthIT extends IntegrationTest {

    @Test
    @DisplayName("given no token, when creating a payment, then 401 AUTHENTICATION_REQUIRED, no row and no provider call")
    void refusesWithoutToken() {
        // given
        UUID transactionUid = UUID.randomUUID();

        // when, then
        anonymousClient.post().uri(PAYMENTS)
                .contentType(MediaType.APPLICATION_JSON)
                .body(deposit(transactionUid, "500.00"))
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.error").isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(paymentRows(transactionUid)).isZero();
        assertThat(providerCalls(TRANSACTIONS, transactionUid)).isEmpty();
    }

    @Test
    @DisplayName("given a user's token, not a service's, when creating a payment, then 403 ACCESS_DENIED and no row")
    void refusesUserToken() {
        // given
        UUID transactionUid = UUID.randomUUID();

        // when, then
        anonymousClient.post().uri(PAYMENTS)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + TestTokens.user())
                .contentType(MediaType.APPLICATION_JSON)
                .body(deposit(transactionUid, "500.00"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.error").isEqualTo("ACCESS_DENIED");
        assertThat(paymentRows(transactionUid)).isZero();
    }

    @Test
    @DisplayName("given a token with the role SERVICE signed by another key, when listing methods, then 401")
    void refusesForeignSignature() {
        // when, then
        anonymousClient.get().uri("/api/v1/payment-methods?currency=UAH&country=UKR")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + TestTokens.signedByAnotherKey())
                .exchange()
                .expectStatus().isUnauthorized();
    }
}
