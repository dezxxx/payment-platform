package com.dezxxx.individuals.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dezxxx.individuals.integration.support.IntegrationTest;
import com.dezxxx.individuals.integration.support.KeycloakAdminProbe;
import com.dezxxx.individuals.integration.support.KeycloakProxy;
import com.dezxxx.individuals.integration.support.KeycloakProxy.CreateAnswer;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.springframework.test.web.reactive.server.WebTestClient;

@DisplayName("Registration when a Keycloak step fails or its answer is lost: what is cleaned up and what is kept")
class KeycloakAccountRecoveryIT extends IntegrationTest {

    private static final String REGISTRATION_PATH = "/api/v1/auth/registration";

    private static final String PASSWORD = "Str0ngPass!";

    private static final Duration CLIENT_GIVES_UP_AFTER = Duration.ofSeconds(2);

    private static final Duration ROLL_BACK_WITHIN = Duration.ofSeconds(15);

    private static final Duration POLL_EVERY = Duration.ofMillis(200);

    private static final String LOOKUP_BY_USER_UID = "GET /admin/realms/" + REALM + "/users?q=";

    private static final KeycloakProxy KEYCLOAK_PROXY = new KeycloakProxy(KEYCLOAK.getAuthServerUrl(), REALM);

    static {
        KEYCLOAK_PROXY.start();
    }

    private final KeycloakAdminProbe keycloak = keycloakAdmin();

    private UUID userUid;

    // a registrar runs after the inherited @DynamicPropertySource, so this address wins over the direct one
    @TestConfiguration
    static class KeycloakThroughTheProxy {

        @Bean
        DynamicPropertyRegistrar keycloakThroughTheProxy() {
            return registry -> registry.add("individuals.keycloak.base-url", KEYCLOAK_PROXY::baseUrl);
        }
    }

    @BeforeEach
    void startEachRegistrationClean() {
        KEYCLOAK_PROXY.reset();
        userUid = PERSON_SERVICE.issueNewUserUid();
    }

    @Test
    @DisplayName("given Keycloak created the account and the answer was lost, when registering, "
            + "then the account and the individual are removed and the email is free again")
    void removesTheAccountCreatedWithoutAnAnswer() {
        // given
        String email = freshEmail("lost-after-create");
        KEYCLOAK_PROXY.answerCreate(CreateAnswer.LOST_AFTER_CREATE);

        // when
        expectRegistrationError(email, HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE");

        // then
        assertThat(keycloak.findUserByEmail(email)).isEmpty();
        assertThat(PERSON_SERVICE.compensatedUserUids()).contains(userUid.toString());
        assertThat(KEYCLOAK_PROXY.receivedRequests()).anyMatch(line -> line.startsWith(LOOKUP_BY_USER_UID));
    }

    @Test
    @DisplayName("given the create never reached Keycloak and the answer was lost, when registering, "
            + "then the lookup finds nothing and only the individual is removed")
    void removesOnlyTheIndividualWhenNoAccountWasCreated() {
        // given
        String email = freshEmail("lost-before-create");
        KEYCLOAK_PROXY.answerCreate(CreateAnswer.LOST_BEFORE_CREATE);

        // when
        expectRegistrationError(email, HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE");

        // then
        assertThat(keycloak.findUserByEmail(email)).isEmpty();
        assertThat(PERSON_SERVICE.compensatedUserUids()).contains(userUid.toString());
        assertThat(KEYCLOAK_PROXY.receivedRequests()).anyMatch(line -> line.startsWith(LOOKUP_BY_USER_UID));
    }

    @Test
    @DisplayName("given the answer was lost and the lookup fails too, when registering, "
            + "then 503 REGISTRATION_INCONSISTENT and both halves stay for support")
    void keepsBothHalvesWhenTheLookupFails() {
        // given
        String email = freshEmail("lookup-fails");
        KEYCLOAK_PROXY.answerCreate(CreateAnswer.LOST_AFTER_CREATE);
        KEYCLOAK_PROXY.failLookups();

        // when
        expectRegistrationError(email, HttpStatus.SERVICE_UNAVAILABLE, "REGISTRATION_INCONSISTENT");

        // then
        Optional<JsonNode> account = keycloak.findUserByEmail(email);
        assertThat(account).isPresent();
        assertThat(keycloak.attributeOf(account.get(), "user_uid")).contains(userUid.toString());
        assertThat(PERSON_SERVICE.compensatedUserUids()).doesNotContain(userUid.toString());
    }

    @Test
    @DisplayName("given the email is already taken in Keycloak, when registering, "
            + "then 409 without any lookup and the new individual is removed")
    void doesNotLookUpAfterARefusal() {
        // given
        String email = freshEmail("taken");
        register(email).expectStatus().isCreated();
        userUid = PERSON_SERVICE.issueNewUserUid();
        KEYCLOAK_PROXY.reset();

        // when
        expectRegistrationError(email, HttpStatus.CONFLICT, "USER_ALREADY_EXISTS");

        // then
        assertThat(KEYCLOAK_PROXY.receivedRequests()).noneMatch(line -> line.startsWith(LOOKUP_BY_USER_UID));
        assertThat(PERSON_SERVICE.compensatedUserUids()).contains(userUid.toString());
    }

    @Test
    @DisplayName("given the role cannot be granted, when registering, "
            + "then the half-made account and the individual are removed and the email is free again")
    void removesTheHalfMadeAccount() {
        // given
        String email = freshEmail("role-fails");
        KEYCLOAK_PROXY.failRoleGrants();

        // when
        expectRegistrationError(email, HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE");

        // then
        assertThat(PERSON_SERVICE.confirmedUserUids()).doesNotContain(userUid.toString());
        assertThat(keycloak.findUserByEmail(email)).isEmpty();
        assertThat(PERSON_SERVICE.compensatedUserUids()).contains(userUid.toString());
    }

    @Test
    @DisplayName("given the role cannot be granted and the half-made account cannot be deleted, when registering, "
            + "then 503 REGISTRATION_INCONSISTENT and both halves stay for support")
    void keepsBothHalvesWhenTheHalfMadeAccountCannotBeDeleted() {
        // given
        String email = freshEmail("delete-fails");
        KEYCLOAK_PROXY.failRoleGrants();
        KEYCLOAK_PROXY.failDeletes();

        // when
        expectRegistrationError(email, HttpStatus.SERVICE_UNAVAILABLE, "REGISTRATION_INCONSISTENT");

        // then
        Optional<JsonNode> account = keycloak.findUserByEmail(email);
        assertThat(account).isPresent();
        assertThat(keycloak.attributeOf(account.get(), "user_uid")).contains(userUid.toString());
        assertThat(PERSON_SERVICE.compensatedUserUids()).doesNotContain(userUid.toString());
    }

    @Test
    @DisplayName("given the client closes the connection while the Keycloak account is created, when registering, "
            + "then the account and the individual are removed in the background and the email is free again")
    void rollsBackWhenTheClientLeaves() {
        // given
        String email = freshEmail("client-left");
        KEYCLOAK_PROXY.answerCreate(CreateAnswer.HELD_AFTER_CREATE);
        WebTestClient impatientClient = client.mutate().responseTimeout(CLIENT_GIVES_UP_AFTER).build();

        // when
        assertThatThrownBy(() -> impatientClient.post()
                .uri(REGISTRATION_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(registrationBody(email, PASSWORD, PASSWORD))
                .exchange())
                .isInstanceOf(IllegalStateException.class);

        // then
        eventually(() -> {
            assertThat(PERSON_SERVICE.compensatedUserUids()).contains(userUid.toString());
            assertThat(keycloak.findUserByEmail(email)).isEmpty();
        });
    }

    @Test
    @DisplayName("The login right after the registration fails: the registration stays confirmed, a later login does not confirm it again")
    void keepsConfirmationWhenTheLoginFails() {
        // given
        String email = freshEmail("login-fails");
        KEYCLOAK_PROXY.failLogins();
        expectRegistrationError(email, HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE");
        KEYCLOAK_PROXY.reset();

        // when
        client.post()
                .uri("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("email", email, "password", PASSWORD))
                .exchange()
                .expectStatus().isOk();

        // then
        assertThat(Collections.frequency(PERSON_SERVICE.confirmedUserUids(), userUid.toString())).isEqualTo(1);
        assertThat(PERSON_SERVICE.compensatedUserUids()).doesNotContain(userUid.toString());
    }

    // the roll-back after a cancel runs on its own, after the client is gone
    private static void eventually(Runnable check) {
        long deadline = System.nanoTime() + ROLL_BACK_WITHIN.toNanos();
        while (true) {
            try {
                check.run();
                return;
            } catch (AssertionError notYet) {
                if (System.nanoTime() > deadline) {
                    throw notYet;
                }
                LockSupport.parkNanos(POLL_EVERY.toNanos());
            }
        }
    }

    private void expectRegistrationError(String email, HttpStatus status, String error) {
        register(email)
                .expectStatus().isEqualTo(status)
                .expectBody()
                .jsonPath("$.error").isEqualTo(error);
    }

    private WebTestClient.ResponseSpec register(String email) {
        return client.post()
                .uri(REGISTRATION_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(registrationBody(email, PASSWORD, PASSWORD))
                .exchange();
    }
}
