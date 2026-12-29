package com.dezxxx.individuals.service;

import com.dezxxx.individuals.api.model.CurrentUserResponseDto;
import com.dezxxx.individuals.api.model.RegistrationRequestDto;
import com.dezxxx.individuals.api.model.TokenResponseDto;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.error.KeycloakAccountOutcomeUnknownException;
import com.dezxxx.individuals.gateway.keycloak.client.KeycloakClient;
import com.dezxxx.individuals.gateway.person.PersonClient;
import com.dezxxx.individuals.gateway.person.PersonProfile;
import com.dezxxx.individuals.logging.RequestLog;
import com.dezxxx.individuals.metrics.AuthMetrics;
import com.dezxxx.individuals.util.CurrentUser;
import com.dezxxx.individuals.util.KeycloakClaims;
import com.dezxxx.individuals.util.Spans;
import io.micrometer.observation.ObservationRegistry;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    private static final Set<String> KEYCLOAK_OWN_ROLES = Set.of("offline_access", "uma_authorization");
    private static final String DEFAULT_ROLES_PREFIX = "default-roles-";

    private static final String ACCOUNT_MAY_REMAIN =
            "the individual is kept, its Keycloak account may exist and could not be looked up or removed";

    private static final String INDIVIDUAL_REMAINS =
            "there is no Keycloak account, the individual could not be removed from person-service";

    private final PersonClient personClient;
    private final KeycloakClient keycloakClient;
    private final TokenService tokenService;
    private final AuthMetrics metrics;
    private final ObservationRegistry observationRegistry;

    public Mono<TokenResponseDto> register(RegistrationRequestDto request) {
        return personClient
                .createPerson(request)
                .transform(span("registration.createPerson"))
                // defer: login() must not run before the account exists
                .flatMap(userUid -> createAccount(request, userUid)
                        // a cancel is no error: onErrorResume does not run for it
                        .doOnCancel(() -> rollBackCancelledRegistration(userUid))
                        .then(Mono.defer(() -> confirmRegistration(userUid)))
                        .then(Mono.defer(() -> login(request))))
                .doFirst(metrics::registrationStarted)
                .doOnError(cause -> metrics.registrationFailed())
                .doOnSuccess(tokens -> {
                    metrics.registrationSucceeded();
                    RequestLog.userUid(tokens.getUserUid());
                    log.info("Registered {}", tokens.getUserUid());
                })
                .transform(span("registration"));
    }

    private Mono<Void> createAccount(RegistrationRequestDto request, UUID userUid) {
        return keycloakClient
                .createAccount(request.getEmail(), request.getFirstName(), request.getLastName(), userUid.toString())
                .transform(span("registration.createAccount"))
                .flatMap(keycloakUserId -> keycloakClient
                        .setAccountPassword(keycloakUserId, request.getPassword())
                        .transform(span("registration.resetPassword"))
                        .then(Mono.defer(() -> keycloakClient.assignPlatformRole(keycloakUserId)
                                .transform(span("registration.assignRole"))))
                        .onErrorResume(cause -> removeHalfMadeAccount(userUid, keycloakUserId, cause)))
                .then()
                .onErrorResume(KeycloakAccountOutcomeUnknownException.class,
                        cause -> removeAccountIfCreated(userUid, cause))
                // the account may still exist: support removes both by user_uid
                .onErrorResume(cause -> !isInconsistent(cause), cause -> compensate(userUid, cause));
    }

    private Mono<Void> removeHalfMadeAccount(UUID userUid, String keycloakUserId, Throwable cause) {
        log.warn("Registration of {} failed after Keycloak account {} was created, removing it",
                userUid, keycloakUserId, cause);
        return rollBackThenFail(keycloakClient.deleteAccount(keycloakUserId)
                .transform(span("registration.rollbackAccount")), userUid, cause, ACCOUNT_MAY_REMAIN);
    }

    // Keycloak has no idempotency key: a lost answer is resolved by a search
    private Mono<Void> removeAccountIfCreated(UUID userUid, KeycloakAccountOutcomeUnknownException cause) {
        log.warn("No clear answer to creating the Keycloak account of {}, looking it up", userUid, cause);
        return rollBackThenFail(deleteAccountByUserUid(userUid)
                .transform(span("registration.removeAccountIfCreated")), userUid, cause, ACCOUNT_MAY_REMAIN);
    }

    // on its own subscription: the client is gone
    private void rollBackCancelledRegistration(UUID userUid) {
        log.warn("Registration of {} was cancelled by the client, rolling it back", userUid);
        deleteAccountByUserUid(userUid)
                .then(Mono.defer(() -> personClient.compensateRegistration(userUid)))
                .subscribe(
                        nothing -> { },
                        failure -> log.error("Inconsistent registration: the cancelled registration of {} could not "
                                + "be rolled back, the individual and maybe its Keycloak account remain", userUid, failure),
                        () -> log.warn("Cancelled registration of {} rolled back", userUid));
    }

    private Mono<Void> deleteAccountByUserUid(UUID userUid) {
        return keycloakClient.findAccountIdByUserUid(userUid.toString())
                .flatMap(keycloakUserId -> keycloakClient.deleteAccount(keycloakUserId)
                        .doOnSuccess(done -> log.warn("Keycloak account {} of {} removed", keycloakUserId, userUid)));
    }

    private Mono<Void> compensate(UUID userUid, Throwable cause) {
        return rollBackThenFail(personClient.compensateRegistration(userUid)
                .transform(span("registration.compensateRegistration"))
                .doOnSuccess(done -> log.warn("Registration of {} rolled back in person-service", userUid)),
                userUid, cause, INDIVIDUAL_REMAINS);
    }

    private Mono<Void> rollBackThenFail(Mono<Void> rollBack, UUID userUid, Throwable cause, String whatRemains) {
        return rollBack
                .onErrorMap(rollBackFailure -> {
                    log.error("Inconsistent registration of {}: {}", userUid, whatRemains, rollBackFailure);
                    return new ApiException(ErrorCode.REGISTRATION_INCONSISTENT,
                            ErrorCode.REGISTRATION_INCONSISTENT.getDefaultMessage(), cause);
                })
                .then(Mono.error(cause));
    }

    private static boolean isInconsistent(Throwable cause) {
        return cause instanceof ApiException failure && failure.getErrorCode() == ErrorCode.REGISTRATION_INCONSISTENT;
    }

    private Mono<Void> confirmRegistration(UUID userUid) {
        return finishEvenIfClientLeaves(personClient.confirmRegistration(userUid)
                .transform(span("registration.confirmRegistration"))
                .doOnError(failure -> log.error("Registration of {} is complete, but person-service did not confirm it: "
                        + "the welcome email may not be sent", userUid, failure))
                .onErrorComplete());
    }

    // cache(): the work goes on when the client disconnects
    private static <T> Mono<T> finishEvenIfClientLeaves(Mono<T> work) {
        return Mono.deferContextual(context -> work.contextWrite(context).cache());
    }

    private Mono<TokenResponseDto> login(RegistrationRequestDto request) {
        return tokenService.issueTokens(request.getEmail(), request.getPassword())
                .transform(span("registration.login"));
    }

    public Mono<TokenResponseDto> login(String email, String password) {
        return tokenService.login(email, password);
    }

    public Mono<TokenResponseDto> refresh(String refreshToken) {
        return tokenService.refresh(refreshToken);
    }

    public Mono<CurrentUserResponseDto> currentUser(Jwt jwt) {
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> personClient.findProfile(userUid)
                        .transform(span("me.findProfile"))
                        .map(profile -> toCurrentUser(jwt, userUid, profile)))
                .transform(span("me"));
    }

    private CurrentUserResponseDto toCurrentUser(Jwt jwt, UUID userUid, PersonProfile profile) {
        return new CurrentUserResponseDto()
                .userUid(userUid)
                .email(profile.email())
                .firstName(profile.firstName())
                .lastName(profile.lastName())
                .roles(platformRoles(jwt))
                .registeredAt(profile.registeredAt());
    }

    private <T> Function<Mono<T>, Mono<T>> span(String name) {
        return Spans.named(name, observationRegistry);
    }

    private static List<String> platformRoles(Jwt jwt) {
        return KeycloakClaims.realmRoles(jwt).stream()
                .filter(role -> !KEYCLOAK_OWN_ROLES.contains(role))
                .filter(role -> !role.startsWith(DEFAULT_ROLES_PREFIX))
                .toList();
    }
}
