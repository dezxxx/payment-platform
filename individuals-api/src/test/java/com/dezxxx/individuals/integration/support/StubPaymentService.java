package com.dezxxx.individuals.integration.support;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

// payment-service: GET /api/v1/payment-methods and POST /api/v1/payments, each with its own answer;
// by default one CARD method in UAH and a payment created PENDING with the provider's id
public final class StubPaymentService {

    public record Received(String method, String uri, String authorization, String body) {
    }

    private record Answer(int status, String contentType, String body, Duration delay) {
    }

    public static final String CARD = "00000000-0000-0000-0000-000000000002";

    public static final String PROVIDER_PAYMENT_ID = "1d2e3f4a-5b6c-4d7e-8f9a-0b1c2d3e4f5a";

    private static final Answer CARD_METHOD = new Answer(200, "application/json", """
            [{"uid":"%s","code":"CARD","name":"Bank card","currencyCode":"UAH","minAmount":10.00,"maxAmount":5000.00}]
            """.formatted(CARD), Duration.ZERO);

    private static final Answer PAYMENT_PENDING = new Answer(201, "application/json", """
            {"paymentId":"5a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","paymentKey":"0b6f4d2e-1c3a-4e5f-8a9b-0c1d2e3f4a5b",\
            "type":"DEPOSIT","status":"PENDING","providerPaymentId":"%s","amount":102.50,"currencyCode":"UAH",\
            "createdAt":"2026-12-08T10:00:00Z","updatedAt":"2026-12-08T10:00:00Z"}
            """.formatted(PROVIDER_PAYMENT_ID), Duration.ZERO);

    private final List<Received> received = new CopyOnWriteArrayList<>();

    private final AtomicReference<Answer> methodsAnswer = new AtomicReference<>(CARD_METHOD);

    private final AtomicReference<Answer> paymentAnswer = new AtomicReference<>(PAYMENT_PENDING);

    private DisposableServer server;

    public void start() {
        server = HttpServer.create()
                .port(0)
                .route(routes -> routes
                        .get("/api/v1/payment-methods", (request, response) -> recordAndAnswer(request, response,
                                methodsAnswer.get()))
                        .post("/api/v1/payments", (request, response) -> recordAndAnswer(request, response,
                                paymentAnswer.get())))
                .bindNow();
    }

    public String baseUrl() {
        return "http://localhost:" + server.port();
    }

    public void reset() {
        received.clear();
        methodsAnswer.set(CARD_METHOD);
        paymentAnswer.set(PAYMENT_PENDING);
    }

    public void answerMethods(String json) {
        methodsAnswer.set(new Answer(200, "application/json", json, Duration.ZERO));
    }

    public void answerPayment(int status, String json) {
        paymentAnswer.set(new Answer(status, "application/json", json, Duration.ZERO));
    }

    public void answerPaymentProblem(int status, String error) {
        answerPaymentProblemLate(status, error, Duration.ZERO);
    }

    public void answerPaymentProblemLate(int status, String error, Duration delay) {
        paymentAnswer.set(new Answer(status, "application/problem+json",
                "{\"status\":" + status + ",\"error\":\"" + error + "\",\"details\":[]}", delay));
    }

    public void answerPaymentLate(Duration delay) {
        paymentAnswer.set(new Answer(PAYMENT_PENDING.status(), PAYMENT_PENDING.contentType(), PAYMENT_PENDING.body(),
                delay));
    }

    public List<Received> received() {
        return List.copyOf(received);
    }

    public List<Received> paymentsCreated() {
        return received.stream().filter(call -> "POST".equals(call.method())).toList();
    }

    private Mono<Void> recordAndAnswer(HttpServerRequest request, HttpServerResponse response, Answer answer) {
        return request.receive().aggregate().asString(StandardCharsets.UTF_8).defaultIfEmpty("")
                .flatMap(body -> {
                    received.add(new Received(request.method().name(), request.uri(),
                            request.requestHeaders().get(HttpHeaderNames.AUTHORIZATION), body));
                    return Mono.delay(answer.delay())
                            .then(response.status(HttpResponseStatus.valueOf(answer.status()))
                                    .header(HttpHeaderNames.CONTENT_TYPE, answer.contentType())
                                    .sendString(Mono.just(answer.body()))
                                    .then());
                });
    }
}
