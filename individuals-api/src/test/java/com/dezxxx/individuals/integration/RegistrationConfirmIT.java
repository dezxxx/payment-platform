package com.dezxxx.individuals.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.individuals.integration.support.IntegrationTest;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

@DisplayName("Confirming a finished registration in person-service: individuals-api with person-service stubbed")
class RegistrationConfirmIT extends IntegrationTest {

    private static final String PASSWORD = "Str0ngPass!";

    private static final Duration CONFIRM_WAIT = Duration.ofSeconds(15);

    @AfterEach
    void personServiceConfirmsAgain() {
        PERSON_SERVICE.answerConfirmation(HttpResponseStatus.NO_CONTENT);
    }

    @Test
    @DisplayName("A finished registration is confirmed in person-service once, and the user gets the tokens")
    void confirmsFinishedRegistration() {
        // given
        UUID userUid = PERSON_SERVICE.issueNewUserUid();

        // when / then
        register(freshEmail("it-confirm"))
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.accessToken").isNotEmpty();

        // then
        await().atMost(CONFIRM_WAIT).untilAsserted(() ->
                assertThat(Collections.frequency(PERSON_SERVICE.confirmedUserUids(), userUid.toString())).isEqualTo(1));
        assertThat(PERSON_SERVICE.compensatedUserUids()).doesNotContain(userUid.toString());
    }

    @Test
    @DisplayName("person-service cannot confirm: it is asked 3 times, the registration still succeeds and is not rolled back")
    void registrationSucceedsWithoutConfirmation() {
        // given
        UUID userUid = PERSON_SERVICE.issueNewUserUid();
        PERSON_SERVICE.answerConfirmation(HttpResponseStatus.SERVICE_UNAVAILABLE);

        // when / then
        register(freshEmail("it-unconfirmed")).expectStatus().isCreated();

        // then
        await().atMost(CONFIRM_WAIT).untilAsserted(() ->
                assertThat(Collections.frequency(PERSON_SERVICE.confirmedUserUids(), userUid.toString())).isEqualTo(3));
        assertThat(PERSON_SERVICE.compensatedUserUids()).doesNotContain(userUid.toString());
    }

    @Test
    @DisplayName("A registration refused before the account is made is never confirmed")
    void refusedRegistrationIsNotConfirmed() {
        // given
        UUID userUid = PERSON_SERVICE.issueNewUserUid();

        // when / then
        client.post()
                .uri("/api/v1/auth/registration")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(registrationBody(freshEmail("it-mismatch"), PASSWORD, "Other0Pass!"))
                .exchange()
                .expectStatus().isBadRequest();

        // then
        assertThat(PERSON_SERVICE.confirmedUserUids()).doesNotContain(userUid.toString());
    }

    private WebTestClient.ResponseSpec register(String email) {
        return client.post()
                .uri("/api/v1/auth/registration")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(registrationBody(email, PASSWORD, PASSWORD))
                .exchange();
    }
}
