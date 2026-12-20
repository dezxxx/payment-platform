package com.dezxxx.individuals.rest;

import com.dezxxx.individuals.api.NotificationsApi;
import com.dezxxx.individuals.api.model.NotificationResponseDto;
import com.dezxxx.individuals.api.model.UpdateNotificationStatusRequestDto;
import com.dezxxx.individuals.service.NotificationService;
import com.dezxxx.individuals.util.CurrentUser;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
public class NotificationController implements NotificationsApi {

    private final NotificationService notificationService;

    @Override
    public Mono<ResponseEntity<Flux<NotificationResponseDto>>> getNotifications(UUID userUid, Integer page,
                                                                                 Integer size,
                                                                                 ServerWebExchange exchange) {
        return CurrentUser.jwt(exchange)
                .flatMap(jwt -> notificationService.getNotifications(jwt, userUid, page, size))
                .map(notifications -> ResponseEntity.ok(Flux.fromIterable(notifications)));
    }

    @Override
    public Mono<ResponseEntity<NotificationResponseDto>> updateNotificationStatus(
            Long id, Mono<UpdateNotificationStatusRequestDto> request, ServerWebExchange exchange) {
        return CurrentUser.jwt(exchange)
                .flatMap(jwt -> request.then(notificationService.markCompleted(jwt, id)))
                .map(ResponseEntity::ok);
    }
}
