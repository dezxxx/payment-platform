package com.dezxxx.individuals.integration.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;
import reactor.netty.http.server.HttpServer;

public final class StubPersonService {

    private static final String INDIVIDUALS_PATH = "/api/v1/individuals";

    private static final String INDIVIDUAL_PATH = "/api/v1/individuals/{id}";

    private static final String COMPENSATION_PATH = "/api/v1/individuals/compensate-registration/{id}";

    private static final String CONFIRMATION_PATH = "/api/v1/individuals/confirm-registration/{id}";

    public static final String CREATED_AT = "2026-12-17T10:00:00Z";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> receivedBodies = new CopyOnWriteArrayList<>();

    private final List<String> receivedAuthorizations = new CopyOnWriteArrayList<>();

    private final AtomicReference<ObjectNode> user = new AtomicReference<>(JSON.createObjectNode());

    private final AtomicReference<UUID> userUid = new AtomicReference<>(UUID.randomUUID());

    private final List<String> compensatedUserUids = new CopyOnWriteArrayList<>();

    private final List<String> confirmedUserUids = new CopyOnWriteArrayList<>();

    private final AtomicReference<HttpResponseStatus> confirmationAnswer =
            new AtomicReference<>(HttpResponseStatus.NO_CONTENT);

    private DisposableServer server;

    public void start() {
        server = HttpServer.create()
                .port(0)
                .route(routes -> routes
                        .post(CONFIRMATION_PATH, (request, response) -> {
                            confirmedUserUids.add(request.param("id"));
                            return response.status(confirmationAnswer.get()).send();
                        })
                        .delete(COMPENSATION_PATH, (request, response) -> {
                            compensatedUserUids.add(request.param("id"));
                            return response.status(HttpResponseStatus.NO_CONTENT).send();
                        })
                        .post(INDIVIDUALS_PATH, (request, response) -> bodyOf(request).flatMap(body -> {
                            receivedBodies.add(body);
                            receivedAuthorizations.add(request.requestHeaders().get(HttpHeaderNames.AUTHORIZATION));
                            user.set(((ObjectNode) read(body).path("user").deepCopy()).put("createdAt", CREATED_AT));
                            return sendIndividual(response, HttpResponseStatus.CREATED);
                        }))
                        .get(INDIVIDUAL_PATH, (request, response) -> sendIndividual(response, HttpResponseStatus.OK))
                        .route(request -> request.method().equals(HttpMethod.PATCH)
                                        && request.uri().startsWith(INDIVIDUALS_PATH + "/"),
                                (request, response) -> bodyOf(request).flatMap(body -> {
                            JsonNode changes = read(body).path("user");
                            user.updateAndGet(current -> {
                                ObjectNode next = current.deepCopy();
                                changes.properties().forEach(field -> next.set(field.getKey(), field.getValue()));
                                return next;
                            });
                            return sendIndividual(response, HttpResponseStatus.OK);
                        })))
                .bindNow();
    }

    public void stop() {
        if (server != null) {
            server.disposeNow();
        }
    }

    public String baseUrl() {
        return "http://localhost:" + server.port();
    }

    public UUID userUid() {
        return userUid.get();
    }

    // a registration gets its own user_uid, as in person-service: a lookup by it must find one account only
    public UUID issueNewUserUid() {
        UUID next = UUID.randomUUID();
        userUid.set(next);
        return next;
    }

    public List<String> confirmedUserUids() {
        return List.copyOf(confirmedUserUids);
    }

    public void answerConfirmation(HttpResponseStatus status) {
        confirmationAnswer.set(status);
    }

    public List<String> compensatedUserUids() {
        return List.copyOf(compensatedUserUids);
    }

    public List<String> receivedAuthorizations() {
        return List.copyOf(receivedAuthorizations);
    }

    public List<String> receivedBodies() {
        return List.copyOf(receivedBodies);
    }

    private static Mono<String> bodyOf(HttpServerRequest request) {
        return request.receive().aggregate().asString(StandardCharsets.UTF_8).defaultIfEmpty("{}");
    }

    private Mono<Void> sendIndividual(HttpServerResponse response, HttpResponseStatus status) {
        ObjectNode individual = JSON.createObjectNode();
        individual.put("id", userUid.get().toString());
        individual.set("user", user.get());
        return response.status(status)
                .header(HttpHeaderNames.CONTENT_TYPE, "application/json")
                .sendString(Mono.just(individual.toString()))
                .then();
    }

    private static JsonNode read(String body) {
        try {
            return JSON.readTree(body);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Not JSON: " + body, ex);
        }
    }
}
