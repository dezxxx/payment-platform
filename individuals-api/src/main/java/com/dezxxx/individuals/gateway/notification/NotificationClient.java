package com.dezxxx.individuals.gateway.notification;

import com.dezxxx.individuals.config.NotificationServiceProperties;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.individuals.util.GatewayErrors;
import com.dezxxx.notification.client.api.NotificationsApi;
import com.dezxxx.notification.client.model.NotificationResponseDto;
import com.dezxxx.notification.client.model.UpdateNotificationStatusRequestDto;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationClient {

    private static final String NOTIFICATION_SERVICE = "notification-service";

    private final NotificationsApi notificationsApi;
    private final NotificationServiceProperties properties;
    private final AuthMetrics metrics;
    private final CircuitBreakerRegistry breakers;

    public Mono<List<NotificationResponseDto>> getNotifications(UUID userUid, int page, int size) {
        return guarded(() -> notificationsApi.getNotifications(userUid, page, size)
                .map(response -> GatewayErrors.bodyOf(response, NOTIFICATION_SERVICE))
                .flatMap(notifications -> notifications.collectList()));
    }

    public Mono<NotificationResponseDto> markCompleted(Long id, UUID userUid) {
        UpdateNotificationStatusRequestDto completed =
                new UpdateNotificationStatusRequestDto(UpdateNotificationStatusRequestDto.StatusEnum.COMPLETED);
        return guarded(() -> notificationsApi.updateNotificationStatus(id, userUid, Mono.just(completed))
                .map(response -> GatewayErrors.bodyOf(response, NOTIFICATION_SERVICE)));
    }

    private <T> Mono<T> guarded(Supplier<Mono<T>> call) {
        return metrics.timeNotificationService(Mono.defer(call))
                .transformDeferred(CircuitBreakerOperator.of(breakers.circuitBreaker(NOTIFICATION_SERVICE)))
                .onErrorMap(WebClientResponseException.class, NotificationClient::translate)
                .transform(GatewayErrors.transportFailures(NOTIFICATION_SERVICE, properties.baseUrl()));
    }

    private static ApiException translate(WebClientResponseException ex) {
        if (ex.getStatusCode().isSameCodeAs(HttpStatus.NOT_FOUND)) {
            return new ApiException(ErrorCode.NOTIFICATION_NOT_FOUND);
        }
        if (ex.getStatusCode().is5xxServerError()) {
            log.warn("notification-service answered {}: {}", ex.getStatusCode().value(), ex.getResponseBodyAsString());
            return new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        log.error("notification-service answered {} to our request: {}",
                ex.getStatusCode().value(), ex.getResponseBodyAsString());
        return new ApiException(ErrorCode.INTERNAL_ERROR);
    }
}
