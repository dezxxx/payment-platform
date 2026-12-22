package com.dezxxx.individuals.service;

import com.dezxxx.individuals.api.model.NotificationResponseDto;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.gateway.notification.NotificationClient;
import com.dezxxx.individuals.mapper.NotificationMapper;
import com.dezxxx.individuals.util.CurrentUser;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

    private final NotificationClient notificationClient;
    private final NotificationMapper notificationMapper;

    public Mono<List<NotificationResponseDto>> getNotifications(Jwt jwt, UUID userUid, int page, int size) {
        return CurrentUser.userUid(jwt)
                .flatMap(ownUserUid -> requireOwnNotifications(ownUserUid, userUid))
                .flatMap(ownUserUid -> notificationClient.getNotifications(ownUserUid, page, size))
                .map(notifications -> notifications.stream().map(notificationMapper::toNotificationResponse).toList());
    }

    public Mono<NotificationResponseDto> markCompleted(Jwt jwt, Long id) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> notificationClient.markCompleted(id, userUid))
                .map(notificationMapper::toNotificationResponse);
    }

    private static Mono<UUID> requireOwnNotifications(UUID ownUserUid, UUID requestedUserUid) {
        if (ownUserUid.equals(requestedUserUid)) {
            return Mono.just(ownUserUid);
        }
        log.warn("User {} asked for the notifications of {}", ownUserUid, requestedUserUid);
        return Mono.error(new ApiException(ErrorCode.NOT_FOUND));
    }
}
