package com.dezxxx.individuals.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.api.model.TokenResponseDto;
import com.dezxxx.individuals.integration.support.IntegrationTest;
import com.dezxxx.individuals.integration.support.KeycloakAdminProbe;
import com.dezxxx.individuals.integration.support.StubPersonService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.reactive.function.client.WebClient;

@DisplayName("Registration against a real Keycloak")
class AuthControllerIT extends IntegrationTest {

    private static final String REGISTRATION_PATH = "/api/v1/auth/registration";

    private static final String LOGIN_PATH = "/api/v1/auth/login";

    private static final String PASSWORD = "Str0ngPass!";

    @Autowired
    private ReactiveJwtDecoder jwtDecoder;

    @Test
    @DisplayName("IT-KC-001: given an unknown email, when registering, then the account exists in the realm")
    void createsTheAccountInTheRealm() {
        // given
        String email = freshEmail("it-kc-001");
        KeycloakAdminProbe keycloak = keycloakAdmin();
        assertThat(keycloak.findUserByEmail(email)).isEmpty();

        // when
        TokenResponseDto tokens = register(email);

        // then
        assertThat(tokens.getAccessToken()).isNotBlank();
        assertThat(tokens.getRefreshToken()).isNotBlank();

        Optional<JsonNode> account = keycloak.findUserByEmail(email);
        assertThat(account).isPresent();
        assertThat(account.get().path("username").asText()).isEqualTo(email);
        assertThat(account.get().path("firstName").asText()).isEqualTo("Ivan");
        assertThat(account.get().path("lastName").asText()).isEqualTo("Ivanov");
        assertThat(account.get().path("enabled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("IT-KC-004: given a registration, when person-service is called, then it gets the service token of"
            + " individuals-api with the realm role SERVICE")
    void callsPersonServiceWithTheServiceToken() {
        // given
        int callsBefore = PERSON_SERVICE.receivedAuthorizations().size();

        // when
        register(freshEmail("it-kc-004"));

        // then
        String authorization = PERSON_SERVICE.receivedAuthorizations().get(callsBefore);
        assertThat(authorization).startsWith("Bearer ");
        Jwt serviceToken = jwtDecoder.decode(authorization.substring("Bearer ".length())).block();
        assertThat(serviceToken.getClaimAsString("azp")).isEqualTo(CLIENT_ID);
        assertThat(serviceToken.<Map<String, List<String>>>getClaim("realm_access").get("roles"))
                .contains("SERVICE");
    }

    @Test
    @DisplayName("IT-KC-002: given a finished registration, when Keycloak is read, then the account carries user_uid")
    void stampsTheDomainIdentifierOnTheAccount() {
        // given
        String email = freshEmail("it-kc-002");
        KeycloakAdminProbe keycloak = keycloakAdmin();

        // when
        TokenResponseDto tokens = register(email);

        // then
        JsonNode account = keycloak.findUserByEmail(email).orElseThrow();
        assertThat(keycloak.attributeOf(account, "user_uid"))
                .contains(PERSON_SERVICE.userUid().toString());

        assertThat(tokens.getUserUid()).isEqualTo(PERSON_SERVICE.userUid());
    }

    @Test
    @DisplayName("IT-KC-003: given a registered account, when logging in, then Keycloak issues a JWT we accept")
    void issuesAVerifiableTokenOnLogin() {
        // given
        String email = freshEmail("it-kc-003");
        register(email);

        // when
        TokenResponseDto tokens = client.post()
                .uri(LOGIN_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "email": "%s", "password": "%s" }
                        """.formatted(email, PASSWORD))
                .exchange()
                .expectStatus().isOk()
                .expectBody(TokenResponseDto.class)
                .returnResult()
                .getResponseBody();

        // then
        assertThat(tokens).isNotNull();
        Jwt accessToken = jwtDecoder.decode(tokens.getAccessToken()).block();

        assertThat(accessToken).isNotNull();
        assertThat(accessToken.getIssuer().toString()).isEqualTo(KEYCLOAK.getAuthServerUrl() + "/realms/" + REALM);
        assertThat(accessToken.getClaimAsString("email")).isEqualTo(email);
        assertThat(accessToken.getClaimAsString("user_uid")).isEqualTo(PERSON_SERVICE.userUid().toString());
        assertThat(accessToken.getExpiresAt()).isNotNull();
    }

    @Test
    @DisplayName("UT-REG-002: given the confirmation does not match, then it answers 400 and Keycloak is never called")
    void rejectsAMismatchedConfirmationWithoutTouchingKeycloak() {
        // given
        String email = freshEmail("ut-reg-002");
        KeycloakAdminProbe keycloak = keycloakAdmin();

        // when
        client.post()
                .uri(REGISTRATION_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(registrationBody(email, PASSWORD, "Different1!"))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.details").value(details ->
                        assertThat(details.toString()).contains("confirmPassword: must match password"));

        // then
        assertThat(keycloak.findUserByEmail(email)).isEmpty();
    }

    @Test
    @DisplayName("given a registered individual whose last name then changes in person-service, "
            + "when asking who am I, then the new last name comes back, not the copy in the token")
    void meShowsTheProfileAsPersonServiceHoldsIt() {
        // given
        String email = freshEmail("me-profile");
        TokenResponseDto tokens = register(email);
        WebClient.create(PERSON_SERVICE.baseUrl())
                .patch()
                .uri("/api/v1/individuals/{id}", tokens.getUserUid())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"user\":{\"lastName\":\"Ivanov-Senior\"}}")
                .retrieve()
                .toBodilessEntity()
                .block();

        // when
        client.get()
                .uri("/api/v1/auth/me")
                .header("Authorization", "Bearer " + tokens.getAccessToken())
                .exchange()
                // then
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.email").isEqualTo(email)
                .jsonPath("$.firstName").isEqualTo("Ivan")
                .jsonPath("$.lastName").isEqualTo("Ivanov-Senior")
                .jsonPath("$.registeredAt").isEqualTo(StubPersonService.CREATED_AT)
                .jsonPath("$.keycloakUserId").doesNotExist()
                .jsonPath("$.emailVerified").doesNotExist();
    }

    private TokenResponseDto register(String email) {
        TokenResponseDto tokens = client.post()
                .uri(REGISTRATION_PATH)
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
