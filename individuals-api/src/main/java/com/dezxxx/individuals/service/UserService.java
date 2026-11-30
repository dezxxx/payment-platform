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
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

// no shared transaction: person-service first (it issues user_uid), then Keycloak, then login
@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    private static final String EMAIL_VERIFIED = "email_verified";

    private static final Set<String> KEYCLOAK_OWN_ROLES = Set.of("offline_access", "uma_authorization");
    private static final String DEFAULT_ROLES_PREFIX = "default-roles-";

    private final PersonClient personClient;
    private final KeycloakClient keycloakClient;
    private final TokenService tokenService;
    private final AuthMetrics metrics;
    private final ObservationRegistry observationRegistry;

    public Mono<TokenResponseDto> register(RegistrationRequestDto request) {
        return personClient
                .createPerson(request)
                .transform(span("registration.createPerson"))
                // defer: otherwise login() runs while the chain is built, before the account exists
                .flatMap(userUid -> createAccount(request, userUid)
                        // a cancel is no error, so no onErrorResume above runs for it
                        .doOnCancel(() -> rollBackCancelledRegistration(userUid))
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
                // an account that may still exist keeps its individual: support removes both by user_uid
                .onErrorResume(cause -> !isInconsistent(cause), cause -> compensate(userUid, cause));
    }

    // without the password or the role the account can never log in, while its email stays taken
    private Mono<Void> removeHalfMadeAccount(UUID userUid, String keycloakUserId, Throwable cause) {
        log.warn("Registration of {} failed after Keycloak account {} was created, removing it",
                userUid, keycloakUserId, cause);
        return keycloakClient.deleteAccount(keycloakUserId)
                .transform(span("registration.rollbackAccount"))
                .onErrorMap(failure -> accountMayRemain(userUid, cause, failure))
                .then(Mono.error(cause));
    }

    // Keycloak has no idempotency key: a lost answer to the create is resolved by searching the account by user_uid
    private Mono<Void> removeAccountIfCreated(UUID userUid, KeycloakAccountOutcomeUnknownException cause) {
        log.warn("No clear answer to creating the Keycloak account of {}, looking it up", userUid, cause);
        return deleteAccountByUserUid(userUid)
                .transform(span("registration.removeAccountIfCreated"))
                .onErrorMap(failure -> accountMayRemain(userUid, cause, failure))
                .then(Mono.error(cause));
    }

    // the client closed the connection: nobody waits for an answer, so the roll-back runs on its own subscription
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

    // the step may have been cut off before its answer, so the account is found by user_uid, not by a known id
    private Mono<Void> deleteAccountByUserUid(UUID userUid) {
        return keycloakClient.findAccountIdByUserUid(userUid.toString())
                .flatMap(keycloakUserId -> keycloakClient.deleteAccount(keycloakUserId)
                        .doOnSuccess(done -> log.warn("Keycloak account {} of {} removed", keycloakUserId, userUid)));
    }

    private Mono<Void> compensate(UUID userUid, Throwable cause) {
        return personClient.compensateRegistration(userUid)
                .transform(span("registration.compensateRegistration"))
                .doOnSuccess(done -> log.warn("Registration of {} rolled back in person-service", userUid))
                .onErrorMap(deleteFailure -> inconsistent(userUid, cause, deleteFailure))
                .then(Mono.error(cause));
    }

    private ApiException accountMayRemain(UUID userUid, Throwable cause, Throwable keycloakFailure) {
        log.error("Inconsistent registration: individual {} is kept in person-service, its Keycloak account "
                + "may exist and could not be looked up or removed", userUid, keycloakFailure);
        return registrationInconsistent(cause);
    }

    private ApiException inconsistent(UUID userUid, Throwable cause, Throwable deleteFailure) {
        log.error("Inconsistent registration: individual {} exists in person-service, its Keycloak account "
                + "failed and deleting the user failed too", userUid, deleteFailure);
        return registrationInconsistent(cause);
    }

    private static ApiException registrationInconsistent(Throwable cause) {
        return new ApiException(ErrorCode.REGISTRATION_INCONSISTENT, ErrorCode.REGISTRATION_INCONSISTENT.getDefaultMessage(), cause);
    }

    private static boolean isInconsistent(Throwable cause) {
        return cause instanceof ApiException failure && failure.getErrorCode() == ErrorCode.REGISTRATION_INCONSISTENT;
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
        String keycloakUserId = jwt.getSubject();
        return CurrentUser.userUid(jwt)
                .flatMap(userUid -> Mono.zip(
                        personClient.findProfile(userUid).transform(span("me.findProfile")),
                        keycloakClient.findRegisteredAt(keycloakUserId).transform(span("me.findRegisteredAt")),
                        (profile, registeredAt) -> toCurrentUser(jwt, userUid, keycloakUserId, profile, registeredAt)))
                .transform(span("me"));
    }

    private CurrentUserResponseDto toCurrentUser(Jwt jwt, UUID userUid, String keycloakUserId,
                                                 PersonProfile profile, OffsetDateTime registeredAt) {
        return new CurrentUserResponseDto()
                .userUid(userUid)
                .keycloakUserId(keycloakUserId)
                .email(profile.email())
                .firstName(profile.firstName())
                .lastName(profile.lastName())
                .emailVerified(jwt.getClaimAsBoolean(EMAIL_VERIFIED))
                .roles(platformRoles(jwt))
                .registeredAt(registeredAt);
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
