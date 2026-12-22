package com.dezxxx.individuals.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.api.model.TokenResponseDto;
import com.dezxxx.individuals.integration.support.IntegrationTest;
import com.dezxxx.individuals.integration.support.StubNotificationService.Received;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

@DisplayName("The user's notifications: individuals-api with notification-service stubbed")
class NotificationIT extends IntegrationTest {

    private static final String PASSWORD = "Str0ngPass!";

    private static final String NOTIFICATION_JSON = """
            {"id":15,"subject":"Welcome!","message":"Your registration is complete","status":"NEW",
             "createdBy":"SYSTEM","createdAt":"2026-12-17T10:00:00Z","modifiedAt":"2026-12-17T10:00:00Z"}
            """;

    private static String accessToken;

    private static UUID userUid;

    @BeforeEach
    void freshStubAndUser() {
        NOTIFICATION_SERVICE.reset();
        if (accessToken == null) {
            userUid = PERSON_SERVICE.issueNewUserUid();
            accessToken = register(freshEmail("it-notification")).getAccessToken();
        }
    }

    @Test
    @DisplayName("The user reads their notifications, notification-service is asked with the service token")
    void readsOwnNotifications() {
        // given
        NOTIFICATION_SERVICE.answer(200, "[" + NOTIFICATION_JSON + "]");

        // when / then
        getNotifications(userUid, "?page=1&size=5")
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[0].id").isEqualTo(15)
                .jsonPath("$[0].subject").isEqualTo("Welcome!")
                .jsonPath("$[0].status").isEqualTo("NEW")
                .jsonPath("$[0].email").doesNotExist();

        // then
        Received call = NOTIFICATION_SERVICE.received().getFirst();
        assertThat(call.uri()).isEqualTo("/api/v1/notifications/" + userUid + "?page=1&size=5");
        assertThat(call.authorization()).startsWith("Bearer ").doesNotContain(accessToken);
    }

    @Test
    @DisplayName("Another user's notifications are not found and notification-service is not asked")
    void foreignNotificationsAreNotFound() {
        // when / then
        getNotifications(UUID.randomUUID(), "")
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("NOT_FOUND");

        // then
        assertThat(NOTIFICATION_SERVICE.received()).isEmpty();
    }

    @Test
    @DisplayName("A page size above 100 is refused before notification-service is asked")
    void tooLargePageIsRefused() {
        // when / then
        getNotifications(userUid, "?size=101").expectStatus().isBadRequest();

        // then
        assertThat(NOTIFICATION_SERVICE.received()).isEmpty();
    }

    @Test
    @DisplayName("A notification is marked as read on behalf of the user from the token")
    void marksNotificationForTokenUser() {
        // given
        NOTIFICATION_SERVICE.answer(200, NOTIFICATION_JSON.replace("\"NEW\"", "\"COMPLETED\""));

        // when / then
        markRead(15, "{\"status\":\"COMPLETED\"}")
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("COMPLETED");

        // then
        Received call = NOTIFICATION_SERVICE.received().getFirst();
        assertThat(call.method()).isEqualTo("PATCH");
        assertThat(call.uri()).isEqualTo("/api/v1/notifications/15/status");
        assertThat(call.userUid()).isEqualTo(userUid.toString());
        assertThat(call.body()).contains("\"status\":\"COMPLETED\"");
    }

    @Test
    @DisplayName("Another status than COMPLETED is refused before notification-service is asked")
    void otherStatusIsRefused() {
        // when / then
        markRead(15, "{\"status\":\"NEW\"}").expectStatus().isBadRequest();

        // then
        assertThat(NOTIFICATION_SERVICE.received()).isEmpty();
    }

    @Test
    @DisplayName("Another user's or a missing notification is not found")
    void missingNotificationIsNotFound() {
        // given
        NOTIFICATION_SERVICE.answerProblem(404, "NOTIFICATION_NOT_FOUND");

        // when / then
        markRead(15, "{\"status\":\"COMPLETED\"}")
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("NOTIFICATION_NOT_FOUND");
    }

    @Test
    @DisplayName("notification-service fails: the user is told it is temporarily unavailable")
    void failingNotificationServiceIsUnavailable() {
        // given
        NOTIFICATION_SERVICE.answerProblem(500, "INTERNAL_ERROR");

        // when / then
        getNotifications(userUid, "")
                .expectStatus().isEqualTo(503)
                .expectBody()
                .jsonPath("$.error").isEqualTo("DEPENDENCY_UNAVAILABLE");
    }

    @Test
    @DisplayName("Without a token the notifications are not shown")
    void anonymousIsRefused() {
        // when / then
        client.get().uri("/api/v1/notifications/" + userUid).exchange().expectStatus().isUnauthorized();

        // then
        assertThat(NOTIFICATION_SERVICE.received()).isEmpty();
    }

    private WebTestClient.ResponseSpec getNotifications(UUID owner, String query) {
        return client.get()
                .uri("/api/v1/notifications/" + owner + query)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .exchange();
    }

    private WebTestClient.ResponseSpec markRead(long id, String body) {
        return client.patch()
                .uri("/api/v1/notifications/" + id + "/status")
                .headers(headers -> headers.setBearerAuth(accessToken))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange();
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
