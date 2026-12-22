package com.dezxxx.individuals.integration.support;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

// stands between individuals-api and the real Keycloak, so the answer to an account create can be lost
public final class KeycloakProxy {

    public enum CreateAnswer { PASSED, LOST_AFTER_CREATE, LOST_BEFORE_CREATE, HELD_AFTER_CREATE }

    // Host is left to the client: Keycloak builds the token issuer from it
    private static final Set<String> HOP_HEADERS = Set.of(
            HttpHeaderNames.HOST.toString(), HttpHeaderNames.CONTENT_LENGTH.toString(),
            HttpHeaderNames.TRANSFER_ENCODING.toString(), HttpHeaderNames.CONNECTION.toString());

    private final HttpClient keycloak;

    private final String usersPath;

    private final List<String> receivedRequests = new CopyOnWriteArrayList<>();

    private volatile CreateAnswer createAnswer = CreateAnswer.PASSED;

    private volatile boolean lookupFails;

    private volatile boolean roleGrantFails;

    private volatile boolean deleteFails;

    private volatile boolean loginFails;

    private DisposableServer server;

    public KeycloakProxy(String keycloakUrl, String realm) {
        this.keycloak = HttpClient.create().baseUrl(keycloakUrl);
        this.usersPath = "/admin/realms/" + realm + "/users";
    }

    public void start() {
        server = HttpServer.create().port(0).handle(this::handle).bindNow();
    }

    public String baseUrl() {
        return "http://localhost:" + server.port();
    }

    public void answerCreate(CreateAnswer answer) {
        createAnswer = answer;
    }

    public void failLookups() {
        lookupFails = true;
    }

    public void failRoleGrants() {
        roleGrantFails = true;
    }

    public void failDeletes() {
        deleteFails = true;
    }

    public void failLogins() {
        loginFails = true;
    }

    public void reset() {
        createAnswer = CreateAnswer.PASSED;
        lookupFails = false;
        roleGrantFails = false;
        deleteFails = false;
        loginFails = false;
        receivedRequests.clear();
    }

    public List<String> receivedRequests() {
        return List.copyOf(receivedRequests);
    }

    private Mono<Void> handle(HttpServerRequest request, HttpServerResponse response) {
        return request.receive().aggregate().asByteArray().defaultIfEmpty(new byte[0])
                .flatMap(body -> answer(request, body, response));
    }

    private Mono<Void> answer(HttpServerRequest request, byte[] body, HttpServerResponse response) {
        receivedRequests.add(request.method().name() + " " + request.uri());
        boolean create = request.method().equals(HttpMethod.POST) && request.fullPath().equals(usersPath);
        boolean lookup = request.method().equals(HttpMethod.GET) && request.fullPath().equals(usersPath);
        boolean roleGrant = request.method().equals(HttpMethod.POST) && request.fullPath().endsWith("/role-mappings/realm");
        boolean delete = request.method().equals(HttpMethod.DELETE) && request.fullPath().startsWith(usersPath + "/");
        boolean login = request.fullPath().endsWith("/token")
                && new String(body, StandardCharsets.UTF_8).contains("grant_type=password");
        if ((create && createAnswer == CreateAnswer.LOST_BEFORE_CREATE) || (lookup && lookupFails)
                || (roleGrant && roleGrantFails) || (delete && deleteFails) || (login && loginFails)) {
            return badGateway(response);
        }
        if (create && createAnswer == CreateAnswer.HELD_AFTER_CREATE) {
            return forward(request, body).then(Mono.never());
        }
        return forward(request, body).flatMap(answer -> create && createAnswer == CreateAnswer.LOST_AFTER_CREATE
                ? badGateway(response)
                : response.status(answer.status())
                        .headers(withoutHopHeaders(answer.headers()))
                        .sendByteArray(Mono.just(answer.body()))
                        .then());
    }

    private Mono<Answer> forward(HttpServerRequest request, byte[] body) {
        return keycloak
                .headers(headers -> headers.set(withoutHopHeaders(request.requestHeaders())))
                .request(request.method())
                .uri(request.uri())
                .send(Mono.just(Unpooled.wrappedBuffer(body)))
                .responseSingle((answer, content) -> content.asByteArray().defaultIfEmpty(new byte[0])
                        .map(bytes -> new Answer(answer.status(), answer.responseHeaders(), bytes)));
    }

    private static Mono<Void> badGateway(HttpServerResponse response) {
        return response.status(HttpResponseStatus.BAD_GATEWAY).send().then();
    }

    private static HttpHeaders withoutHopHeaders(HttpHeaders source) {
        HttpHeaders copy = source.copy();
        HOP_HEADERS.forEach(copy::remove);
        return copy;
    }

    private record Answer(HttpResponseStatus status, HttpHeaders headers, byte[] body) {
    }
}
