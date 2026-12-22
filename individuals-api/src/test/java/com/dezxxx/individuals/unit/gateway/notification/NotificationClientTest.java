package com.dezxxx.individuals.unit.gateway.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.config.NotificationServiceProperties;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.gateway.notification.NotificationClient;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.notification.client.api.NotificationsApi;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ConnectException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.WebClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@DisplayName("NotificationClient")
class NotificationClientTest {

    private static final NotificationServiceProperties PROPERTIES =
            new NotificationServiceProperties("http://notification-service", Duration.ofSeconds(5));

    private static final UUID USER_UID = UUID.fromString("6f1d2a4e-8c3b-4a7f-9e2d-1b5c7a9f0e33");

    private static final String NOTIFICATION_JSON = """
            {"id":15,"subject":"Welcome!","message":"Your registration is complete","status":"NEW",
             "createdBy":"SYSTEM","createdAt":"2026-12-17T10:00:00Z","modifiedAt":"2026-12-17T10:00:00Z"}
            """;

    @Test
    @DisplayName("The list is asked for the user's notifications with the page and its size")
    void readsPageOfNotifications() {
        // given
        AtomicReference<ClientRequest> sent = new AtomicReference<>();
        NotificationClient client = clientAnswering(sent, json(HttpStatus.OK, "[" + NOTIFICATION_JSON + "]"));

        // when / then
        StepVerifier.create(client.getNotifications(USER_UID, 2, 10))
                .assertNext(notifications -> assertThat(notifications).hasSize(1))
                .verifyComplete();

        // then
        assertThat(sent.get().method()).isEqualTo(HttpMethod.GET);
        assertThat(sent.get().url().getPath()).isEqualTo("/api/v1/notifications/" + USER_UID);
        assertThat(sent.get().url().getQuery()).contains("page=2").contains("size=10");
    }

    @Test
    @DisplayName("A notification is marked as read on behalf of the user from the token")
    void marksNotificationForUser() {
        // given
        AtomicReference<ClientRequest> sent = new AtomicReference<>();
        NotificationClient client = clientAnswering(sent, json(HttpStatus.OK, NOTIFICATION_JSON));

        // when / then
        StepVerifier.create(client.markCompleted(15L, USER_UID))
                .assertNext(notification -> assertThat(notification.getId()).isEqualTo(15L))
                .verifyComplete();

        // then
        assertThat(sent.get().method()).isEqualTo(HttpMethod.PATCH);
        assertThat(sent.get().url().getPath()).isEqualTo("/api/v1/notifications/15/status");
        assertThat(sent.get().headers().getFirst("X-User-Uid")).isEqualTo(USER_UID.toString());
    }

    @Test
    @DisplayName("Another user's notification is not found")
    void foreignNotificationIsNotFound() {
        // given
        NotificationClient client = clientAnswering(new AtomicReference<>(), json(HttpStatus.NOT_FOUND,
                "{\"status\":404,\"error\":\"NOTIFICATION_NOT_FOUND\",\"details\":[]}"));

        // when / then
        expectError(client.markCompleted(15L, USER_UID), ErrorCode.NOTIFICATION_NOT_FOUND);
    }

    @Test
    @DisplayName("notification-service fails: the user is told it is temporarily unavailable")
    void serverErrorIsUnavailable() {
        // given
        NotificationClient client = clientAnswering(new AtomicReference<>(), json(HttpStatus.INTERNAL_SERVER_ERROR,
                "{\"status\":500,\"error\":\"INTERNAL_ERROR\",\"details\":[]}"));

        // when / then
        expectError(client.getNotifications(USER_UID, 0, 20), ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Test
    @DisplayName("notification-service is not reachable: the user is told it is temporarily unavailable")
    void unreachableIsUnavailable() {
        // given
        NotificationClient client = client(request -> Mono.error(new ConnectException("Connection refused")));

        // when / then
        expectError(client.getNotifications(USER_UID, 0, 20), ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Test
    @DisplayName("notification-service refuses our own request: it is our bug, not the user's")
    void badRequestIsOurBug() {
        // given
        NotificationClient client = clientAnswering(new AtomicReference<>(), json(HttpStatus.BAD_REQUEST,
                "{\"status\":400,\"error\":\"VALIDATION_ERROR\",\"details\":[\"size: must be <= 100\"]}"));

        // when / then
        expectError(client.getNotifications(USER_UID, 0, 20), ErrorCode.INTERNAL_ERROR);
    }

    private static NotificationClient clientAnswering(AtomicReference<ClientRequest> sent, ClientResponse response) {
        return client(request -> {
            sent.set(request);
            return Mono.just(response);
        });
    }

    private static NotificationClient client(ExchangeFunction exchange) {
        WebClient webClient = WebClient.builder()
                .baseUrl(PROPERTIES.baseUrl())
                .exchangeFunction(exchange)
                .build();
        NotificationsApi api = HttpServiceProxyFactory.builderFor(WebClientAdapter.create(webClient))
                .build()
                .createClient(NotificationsApi.class);
        return new NotificationClient(api, PROPERTIES, new AuthMetrics(new SimpleMeterRegistry()),
                CircuitBreakerRegistry.ofDefaults());
    }

    private static ClientResponse json(HttpStatus status, String body) {
        return ClientResponse.create(status)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(body)
                .build();
    }

    private static void expectError(Mono<?> call, ErrorCode expected) {
        StepVerifier.create(call)
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getErrorCode()).isEqualTo(expected))
                .verify();
    }
}
