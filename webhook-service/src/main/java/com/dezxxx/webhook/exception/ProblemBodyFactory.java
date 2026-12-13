package com.dezxxx.webhook.exception;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

// one RFC 9457 body for both writers: the signature filter answers before Spring MVC, the handler after it
@Component
@RequiredArgsConstructor
public class ProblemBodyFactory {

    private static final String PROBLEM_TYPE_BASE = "https://example.org/problems/";

    private static final String NO_TRACE = "unavailable";

    private final Tracer tracer;
    private final Clock clock;

    public Map<String, Object> problemBody(ErrorCode code, String path) {
        return problemBody(code.getStatus(), code.name(), code.getDefaultMessage(), path);
    }

    public Map<String, Object> problemBody(HttpStatus status, String error, String detail, String path) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", PROBLEM_TYPE_BASE + error.toLowerCase(Locale.ROOT).replace('_', '-'));
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("detail", detail);
        body.put("instance", path);
        body.put("timestamp", OffsetDateTime.now(clock));
        body.put("error", error);
        body.put("traceId", currentTraceId());
        body.put("details", List.of());
        return body;
    }

    private String currentTraceId() {
        Span span = tracer.currentSpan();
        return span == null ? NO_TRACE : span.context().traceId();
    }
}
