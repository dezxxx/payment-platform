package com.dezxxx.individuals.integration.support;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

public final class StubNotificationService {

    public record Received(String method, String uri, String userUid, String authorization, String body) {
    }

    private record Answer(int status, String body) {
    }

    private final List<Received> received = new CopyOnWriteArrayList<>();

    private final AtomicReference<Answer> answer = new AtomicReference<>(new Answer(200, "[]"));

    private DisposableServer server;

    public void start() {
        server = HttpServer.create()
                .port(0)
                .handle((request, response) -> bodyOf(request).flatMap(body -> {
                    received.add(new Received(request.method().name(), request.uri(),
                            request.requestHeaders().get("X-User-Uid"),
                            request.requestHeaders().get(HttpHeaderNames.AUTHORIZATION), body));
                    return send(response, answer.get());
                }))
                .bindNow();
    }

    public String baseUrl() {
        return "http://localhost:" + server.port();
    }

    public void reset() {
        received.clear();
        answer.set(new Answer(200, "[]"));
    }

    public void answer(int status, String body) {
        answer.set(new Answer(status, body));
    }

    public void answerProblem(int status, String error) {
        answer.set(new Answer(status, "{\"status\":" + status + ",\"error\":\"" + error + "\",\"details\":[]}"));
    }

    public List<Received> received() {
        return List.copyOf(received);
    }

    private static Mono<String> bodyOf(HttpServerRequest request) {
        return request.receive().aggregate().asString(StandardCharsets.UTF_8).defaultIfEmpty("");
    }

    private static Mono<Void> send(HttpServerResponse response, Answer answer) {
        String contentType = answer.status() < 400 ? "application/json" : "application/problem+json";
        return response.status(HttpResponseStatus.valueOf(answer.status()))
                .header(HttpHeaderNames.CONTENT_TYPE, contentType)
                .sendString(Mono.just(answer.body()))
                .then();
    }
}
