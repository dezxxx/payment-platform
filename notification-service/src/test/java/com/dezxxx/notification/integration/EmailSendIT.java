package com.dezxxx.notification.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dezxxx.notification.integration.support.IntegrationTest;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Emails go from the queue to the mail server")
class EmailSendIT extends IntegrationTest {

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    @DisplayName("The user gets the welcome email once and the queue remembers it is sent")
    void welcomeEmailReachesMailServer() throws Exception {
        // given
        String email = freshEmail("mailbox");

        // when
        long notificationId = queueWelcomeEmail(email);

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(emailRow(notificationId).get("sent_at")).isNotNull());
        assertThat(mailsTo(email)).contains("\"messages_count\":1").contains("Welcome!");
        assertThat(emailRow(notificationId).get("failed_at")).isNull();
    }

    @Test
    @DisplayName("A malformed address is not tried again and does not hold the next email")
    void malformedAddressIsSetAside() {
        // given
        String goodEmail = freshEmail("after-bad");

        // when
        long badId = queueWelcomeEmail("not an email");
        long goodId = queueWelcomeEmail(goodEmail);

        // then
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(emailRow(badId).get("failed_at")).isNotNull();
            assertThat(emailRow(goodId).get("sent_at")).isNotNull();
        });
        assertThat(emailRow(badId)).containsEntry("failure_reason", "The recipient's address is refused");
        assertThat(emailRow(badId).get("sent_at")).isNull();
    }

    @Test
    @DisplayName("While the mail server is down, the user sees the notification; the email goes out after it is back")
    void emailWaitsForMailServer() throws Exception {
        // given
        String email = freshEmail("smtp-down");
        long notificationId;
        MAILPIT.getDockerClient().pauseContainerCmd(MAILPIT.getContainerId()).exec();
        try {
            // when
            notificationId = queueWelcomeEmail(email);
            await().atMost(WAIT).untilAsserted(() -> assertThat(isPostponed(notificationId)).isTrue());

            // then
            UUID userUid = jdbc.queryForObject("select user_uid from notifications where id = ?", UUID.class, notificationId);
            client.get().uri("/api/v1/notifications/{userUid}", userUid).exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$[0].id").isEqualTo(notificationId)
                    .jsonPath("$[0].status").isEqualTo("NEW");
            assertThat(emailRow(notificationId).get("sent_at")).isNull();
        } finally {
            MAILPIT.getDockerClient().unpauseContainerCmd(MAILPIT.getContainerId()).exec();
        }

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(emailRow(notificationId).get("sent_at")).isNotNull());
        assertThat(mailsTo(email)).contains("\"messages_count\":1");
    }

    private boolean isPostponed(long notificationId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select o.next_attempt_at > n.created_at + interval '1 second'
                from email_outbox o join notifications n on n.id = o.notification_id
                where o.notification_id = ?
                """, Boolean.class, notificationId));
    }

    private long queueWelcomeEmail(String recipient) {
        Long id = jdbc.queryForObject("""
                insert into notifications (event_id, user_uid, subject, message, created_by)
                values (?, ?, 'Welcome!', 'Your registration is complete', 'SYSTEM')
                returning id
                """, Long.class, UUID.randomUUID(), UUID.randomUUID());
        jdbc.update("insert into email_outbox (notification_id, recipient) values (?, ?)", id, recipient);
        return id == null ? 0 : id;
    }

    private Map<String, Object> emailRow(long notificationId) {
        return jdbc.queryForMap("select sent_at, failed_at, failure_reason from email_outbox where notification_id = ?",
                notificationId);
    }

    private String mailsTo(String email) throws IOException, InterruptedException {
        String query = URLEncoder.encode("to:" + email, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(mailpitApiUrl() + "/search?query=" + query)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }
}
