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

// the merchant's notificationUrl: records every webhook and answers with the queued statuses, 200 when none is queued
public class FakeWebhookReceiver {

    private static final int OK = 200;

    private final Queue<Integer> statuses = new ConcurrentLinkedQueue<>();

    private final List<ReceivedWebhook> received = new CopyOnWriteArrayList<>();

    private HttpServer server;

    public record ReceivedWebhook(String path, String signature, String body) {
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
            this.statuses.add(status);
        }
    }

    public List<ReceivedWebhook> received() {
        return List.copyOf(received);
    }

    public void reset() {
        statuses.clear();
        received.clear();
    }

    private void recordAndAnswer(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            received.add(new ReceivedWebhook(exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("X-Signature"),
                    new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        }
        Integer next = statuses.poll();
        exchange.sendResponseHeaders(next == null ? OK : next, -1);
        exchange.close();
    }
}
