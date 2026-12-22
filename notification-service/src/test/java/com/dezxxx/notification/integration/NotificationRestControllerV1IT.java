package com.dezxxx.notification.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.notification.integration.support.IntegrationTest;
import com.dezxxx.notification.integration.support.TestTokens;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

@DisplayName("The notifications of a user over REST")
class NotificationRestControllerV1IT extends IntegrationTest {

    private static final String COMPLETED = "{\"status\":\"COMPLETED\"}";

    @Test
    @DisplayName("The user sees only their own notifications, newest first, page by page")
    void listsOwnNotificationsNewestFirst() {
        // given
        UUID userUid = UUID.randomUUID();
        long older = insertNotification(userUid, "NEW");
        long newer = insertNotification(userUid, "COMPLETED");
        insertNotification(UUID.randomUUID(), "NEW");

        // when / then
        client.get().uri("/api/v1/notifications/{userUid}?page=0&size=1", userUid).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].id").isEqualTo(newer)
                .jsonPath("$[0].status").isEqualTo("COMPLETED")
                .jsonPath("$[0].recipient").doesNotExist();
        client.get().uri("/api/v1/notifications/{userUid}?page=1&size=1", userUid).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[0].id").isEqualTo(older);
    }

    @Test
    @DisplayName("A user without notifications gets an empty list")
    void emptyListForNewUser() {
        // when / then
        client.get().uri("/api/v1/notifications/{userUid}", UUID.randomUUID()).exchange()
                .expectStatus().isOk()
                .expectBody()
                .json("[]");
    }

    @Test
    @DisplayName("A notification is marked as read once, a repeat answers the same and changes nothing")
    void marksAsReadOnce() {
        // given
        UUID userUid = UUID.randomUUID();
        long id = insertNotification(userUid, "NEW");

        // when / then
        markRead(client, id, userUid).expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("COMPLETED");
        Object modifiedAt = jdbc.queryForObject("select modified_at from notifications where id = ?", Object.class, id);
        markRead(client, id, userUid).expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("COMPLETED");

        // then
        assertThat(jdbc.queryForObject("select modified_at from notifications where id = ?", Object.class, id))
                .isEqualTo(modifiedAt);
    }

    @Test
    @DisplayName("Another user's notification is not found and stays unread")
    void foreignNotificationIsNotFound() {
        // given
        long id = insertNotification(UUID.randomUUID(), "NEW");

        // when / then
        markRead(client, id, UUID.randomUUID()).expectStatus().isNotFound()
                .expectBody().jsonPath("$.error").isEqualTo("NOTIFICATION_NOT_FOUND");

        // then
        assertThat(jdbc.queryForObject("select notification_status from notifications where id = ?", String.class, id))
                .isEqualTo("NEW");
    }

    @Test
    @DisplayName("Without the owner in the X-User-Uid header nothing is changed")
    void missingOwnerIsRefused() {
        // given
        long id = insertNotification(UUID.randomUUID(), "NEW");

        // when / then
        client.patch().uri("/api/v1/notifications/{id}/status", id)
                .contentType(MediaType.APPLICATION_JSON)
                .body(COMPLETED)
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.details[0]").isEqualTo("X-User-Uid: is required");
    }

    @Test
    @DisplayName("A notification cannot be set back to unread")
    void otherStatusIsRefused() {
        // given
        UUID userUid = UUID.randomUUID();
        long id = insertNotification(userUid, "COMPLETED");

        // when / then
        client.patch().uri("/api/v1/notifications/{id}/status", id)
                .header("X-User-Uid", userUid.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"status\":\"NEW\"}")
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("A caller without a token or with a user token gets nothing")
    void onlyPlatformServicesAreLetIn() {
        // given
        UUID userUid = UUID.randomUUID();
        RestTestClient userClient = anonymousClient.mutate()
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + TestTokens.user())
                .build();

        // when / then
        anonymousClient.get().uri("/api/v1/notifications/{userUid}", userUid).exchange()
                .expectStatus().isUnauthorized();
        userClient.get().uri("/api/v1/notifications/{userUid}", userUid).exchange()
                .expectStatus().isForbidden();
    }

    private static RestTestClient.ResponseSpec markRead(RestTestClient caller, long id, UUID userUid) {
        return caller.patch().uri("/api/v1/notifications/{id}/status", id)
                .header("X-User-Uid", userUid.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(COMPLETED)
                .exchange();
    }
}
