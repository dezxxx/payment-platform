package com.dezxxx.provider.integration.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

// the merchant's notificationUrl: records every webhook and answers with the queued answers, 200 when none is queued
public class FakeWebhookReceiver {

    private static final int OK = 200;

    private final Queue<Answer> answers = new ConcurrentLinkedQueue<>();

    private final List<ReceivedWebhook> received = new CopyOnWriteArrayList<>();

    private HttpServer server;

    public record ReceivedWebhook(String path, String timestamp, String signature, String body) {
    }

    private record Answer(int status, String location) {
    }

    public void start() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException ex) {
            throw new IllegalStateException("Fake webhook receiver did not start", ex);
        }
        server.createContext("/", this::recordAndAnswer);
        server.start();
    }

    public String url(String path) {
        return "http://localhost:" + server.getAddress().getPort() + path;
    }

    public void willAnswer(int... statuses) {
        for (int status : statuses) {
            answers.add(new Answer(status, null));
        }
    }

    public void willRedirect(int status, String location) {
        answers.add(new Answer(status, location));
    }

    public List<ReceivedWebhook> received() {
        return List.copyOf(received);
    }

    public void reset() {
        answers.clear();
        received.clear();
    }

    private void recordAndAnswer(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            received.add(new ReceivedWebhook(exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("X-Webhook-Timestamp"),
                    exchange.getRequestHeaders().getFirst("X-Webhook-Signature"),
                    new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        }
        Answer next = answers.poll();
        if (next != null && next.location() != null) {
            exchange.getResponseHeaders().add("Location", next.location());
        }
        exchange.sendResponseHeaders(next == null ? OK : next.status(), -1);
        exchange.close();
    }
}
