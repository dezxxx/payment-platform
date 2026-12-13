package com.dezxxx.individuals.util;

import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

@Slf4j
public final class GatewayErrors {

    // the codes payment-service passes on for the provider's refusal, as 502 / 503
    public static final Set<String> PROVIDER_REFUSALS = Set.of("PROVIDER_REJECTED", "PROVIDER_UNAVAILABLE");

    private static final String NO_ERROR = "";

    private GatewayErrors() {
        throw new UnsupportedOperationException("Utility class");
    }

    public static <T> Function<Mono<T>, Mono<T>> transportFailures(String dependency, String baseUrl) {
        return mono -> mono.onErrorMap(
                ex -> !(ex instanceof ApiException),
                ex -> {
                    log.error("{} is unreachable at {}", dependency, baseUrl, ex);
                    return new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
                });
    }

    public static <T> T bodyOf(ResponseEntity<T> response, String dependency) {
        T body = response.getBody();
        if (body == null) {
            log.error("{} answered {} without a body", dependency, response.getStatusCode());
            throw new ApiException(ErrorCode.INTERNAL_ERROR);
        }
        return body;
    }

    // empty when the body carries no code or cannot be read
    public static String errorCodeOf(WebClientResponseException ex) {
        try {
            Map<?, ?> problem = ex.getResponseBodyAs(Map.class);
            return problem == null || problem.get("error") == null ? NO_ERROR : problem.get("error").toString();
        } catch (RuntimeException unreadable) {
            return NO_ERROR;
        }
    }
}
