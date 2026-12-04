package com.dezxxx.webhook.integration.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

// the bank's POST /api/v1/transactions and /api/v1/payouts: records every call and answers with the queued answers,
// 201 when none is queued
public class FakeBank {

    private static final int CREATED = 201;

    private final Queue<Answer> answers = new ConcurrentLinkedQueue<>();

    private final List<ReceivedCall> received = new CopyOnWriteArrayList<>();

    private HttpServer server;

    public record Answer(int status, String body, Duration delay) {
    }

    public record ReceivedCall(String path, String authorization, String body) {
    }

    public void start() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException ex) {
            throw new IllegalStateException("Fake bank did not start", ex);
        }
        server.createContext("/", this::recordAndAnswer);
        // a slow answer must not hold the retry that comes after it
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public void willAnswer(int status, String body) {
        answers.add(new Answer(status, body, Duration.ZERO));
    }

    public void willAnswerAfter(Duration delay) {
        answers.add(new Answer(CREATED, null, delay));
    }

    public List<ReceivedCall> callsFor(String externalId) {
        return received.stream().filter(call -> call.body().contains(externalId)).toList();
    }

    public void reset() {
        answers.clear();
        received.clear();
    }

    private void recordAndAnswer(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            received.add(new ReceivedCall(exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        }
        Answer answer = answers.poll();
        if (answer == null) {
            answer = new Answer(CREATED, null, Duration.ZERO);
        }
        pause(answer.delay());
        if (answer.body() == null) {
            exchange.sendResponseHeaders(answer.status(), -1);
        } else {
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(answer.status(), body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
        exchange.close();
    }

    private static void pause(Duration delay) {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
