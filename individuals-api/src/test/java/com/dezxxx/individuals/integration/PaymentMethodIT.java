package com.dezxxx.individuals.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.api.model.TokenResponseDto;
import com.dezxxx.individuals.integration.support.IntegrationTest;
import com.dezxxx.individuals.integration.support.StubPaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

@DisplayName("Payment methods through individuals-api: the country from person-service, the list from payment-service")
class PaymentMethodIT extends IntegrationTest {

    private static final String METHODS = "/api/v1/payment-methods?currency=UAH";

    private static final String PASSWORD = "Str0ngPass!";

    private static String accessToken;

    @BeforeEach
    void freshStubsAndUser() {
        PAYMENT_SERVICE.reset();
        if (accessToken == null) {
            accessToken = register(freshEmail("it-methods")).getAccessToken();
        }
    }

    @Test
    @DisplayName("given a user in UKR, when listing methods for UAH, then payment-service is asked for UAH and UKR with the service token and the list reaches the client")
    void methodsForTheUsersCountry() {
        // when / then
        authorized(client.get().uri(METHODS))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].uid").isEqualTo(StubPaymentService.CARD)
                .jsonPath("$[0].code").isEqualTo("CARD")
                .jsonPath("$[0].maxAmount").isEqualTo(5000.0);

        // then
        StubPaymentService.Received call = PAYMENT_SERVICE.received().getFirst();
        assertThat(call.uri()).contains("currency=UAH").contains("country=UKR");
        assertThat(call.authorization()).startsWith("Bearer ").isNotEqualTo("Bearer " + accessToken);
    }

    @Test
    @DisplayName("given no method fits, when listing methods, then 200 with an empty list")
    void noMethods() {
        // given
        PAYMENT_SERVICE.answerMethods("[]");

        // when / then
        authorized(client.get().uri(METHODS))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(0);
    }

    @Test
    @DisplayName("given no token, when listing methods, then 401 and payment-service is not called")
    void noToken() {
        // when / then
        client.get().uri(METHODS)
                .exchange()
                .expectStatus().isUnauthorized();

        // then
        assertThat(PAYMENT_SERVICE.received()).isEmpty();
    }

    @Test
    @DisplayName("given a currency that breaks the contract, when listing methods, then 400 and payment-service is not called")
    void badCurrency() {
        // when / then
        authorized(client.get().uri("/api/v1/payment-methods?currency=uah"))
                .exchange()
                .expectStatus().isBadRequest();

        // then
        assertThat(PAYMENT_SERVICE.received()).isEmpty();
    }

    private static <S extends WebTestClient.RequestHeadersSpec<?>> S authorized(S request) {
        request.header("Authorization", "Bearer " + accessToken);
        return request;
    }

    private TokenResponseDto register(String email) {
        TokenResponseDto tokens = client.post()
                .uri("/api/v1/auth/registration")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(registrationBody(email, PASSWORD, PASSWORD))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(TokenResponseDto.class)
                .returnResult()
                .getResponseBody();

        assertThat(tokens).isNotNull();
        return tokens;
    }
}
