package com.dezxxx.individuals.unit.gateway.keycloak;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.individuals.config.KeycloakProperties;
import com.dezxxx.individuals.error.ApiException;
import com.dezxxx.individuals.error.ErrorCode;
import com.dezxxx.individuals.error.KeycloakAccountOutcomeUnknownException;
import com.dezxxx.individuals.gateway.keycloak.client.KeycloakClient;
import com.dezxxx.individuals.metrics.AuthMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@DisplayName("KeycloakClient")
class KeycloakClientTest {

    private static final KeycloakProperties PROPERTIES = new KeycloakProperties(
            "http://keycloak", "payment-platform", "individuals-api", "secret", Duration.ofSeconds(5));

    @Test
    @DisplayName("given a live token, when asked twice, then Keycloak is called once")
    void reusesALiveToken() {
        AtomicInteger calls = new AtomicInteger();
        KeycloakClient client = clientAnswering(calls, tokenBody("token-1", 300));

        StepVerifier.create(client.adminLogin()).expectNext("token-1").verifyComplete();
        StepVerifier.create(client.adminLogin()).expectNext("token-1").verifyComplete();

        assertThat(calls).hasValue(1);
    }

    @Test
    @DisplayName("given a token about to expire, when asked again, then a fresh one is fetched")
    void refetchesATokenAboutToExpire() {
        AtomicInteger calls = new AtomicInteger();
        KeycloakClient client = clientAnswering(calls, tokenBody("short-lived", 5));

        StepVerifier.create(client.adminLogin()).expectNext("short-lived").verifyComplete();
        StepVerifier.create(client.adminLogin()).expectNext("short-lived").verifyComplete();

        assertThat(calls).hasValue(2);
    }

    @Test
    @DisplayName("given Keycloak failed once, when asked again, then the failure is not cached")
    void doesNotCacheAFailure() {
        AtomicInteger calls = new AtomicInteger();
        WebClient webClient = WebClient.builder()
                .baseUrl(PROPERTIES.baseUrl())
                .exchangeFunction(request -> Mono.just(calls.incrementAndGet() == 1
                        ? ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE).build()
                        : json(tokenBody("after-outage", 300))))
                .build();
        KeycloakClient client = new KeycloakClient(webClient, PROPERTIES, new AuthMetrics(new SimpleMeterRegistry()));

        StepVerifier.create(client.adminLogin()).expectError().verify();
        StepVerifier.create(client.adminLogin()).expectNext("after-outage").verifyComplete();

        assertThat(calls).hasValue(2);
    }

    private static final String OIDC_BODY = "{\"error\":\"%s\",\"error_description\":\"%s\"}";
    private static final String ADMIN_BODY = "{\"errorMessage\":\"%s\"}";

    @Test
    @DisplayName("given a wrong password, then it is our 401 rather than Keycloak's 400")
    void wrongPasswordIsUnauthorized() {
        expectFailure(error(HttpStatus.BAD_REQUEST, OIDC_BODY.formatted("invalid_grant", "Invalid user credentials")),
                ErrorCode.INVALID_CREDENTIALS, HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("given an account that was never finished, then it is still 401")
    void unfinishedAccountIsUnauthorized() {
        expectFailure(error(HttpStatus.BAD_REQUEST, OIDC_BODY.formatted("invalid_grant", "Account is not fully set up")),
                ErrorCode.INVALID_CREDENTIALS, HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("given our own client secret is wrong, then the caller is not blamed for it")
    void wrongClientSecretIsOurError() {
        expectFailure(error(HttpStatus.UNAUTHORIZED, OIDC_BODY.formatted("invalid_client", "Invalid client credentials")),
                ErrorCode.INTERNAL_ERROR, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @Test
    @DisplayName("given Keycloak 26's wording for a bad client, then it lands on the same code")
    void keycloak26ClientWordingIsOurError() {
        expectFailure(error(HttpStatus.UNAUTHORIZED, OIDC_BODY.formatted("unauthorized_client", "Invalid client credentials")),
                ErrorCode.INTERNAL_ERROR, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @Test
    @DisplayName("given the address is taken, then it stays a conflict")
    void takenAddressIsConflict() {
        expectFailure(error(HttpStatus.CONFLICT, ADMIN_BODY.formatted("User exists with same email")),
                ErrorCode.USER_ALREADY_EXISTS, HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("given the account is gone, then it stays not found")
    void missingAccountIsNotFound() {
        expectFailure(error(HttpStatus.NOT_FOUND, ADMIN_BODY.formatted("User not found")),
                ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("given Keycloak itself broke, then it is a dependency being down")
    void keycloakFailureIsDependencyUnavailable() {
        expectFailure(error(HttpStatus.INTERNAL_SERVER_ERROR, ADMIN_BODY.formatted("boom")),
                ErrorCode.DEPENDENCY_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    @DisplayName("given a 4xx we did not foresee, then it is our bug and not the caller's")
    void unforeseen4xxIsOurError() {
        expectFailure(error(HttpStatus.BAD_REQUEST, ADMIN_BODY.formatted("Invalid user profile attribute")),
                ErrorCode.INTERNAL_ERROR, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @Test
    @DisplayName("given a failure with no body, then the status still decides")
    void emptyBodyKeepsTheStatus() {
        expectFailure(ClientResponse.create(HttpStatus.CONFLICT).build(),
                ErrorCode.USER_ALREADY_EXISTS, HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("given a body that is not JSON, then it does not fail on top of the failure")
    void nonJsonBodyKeepsTheStatus() {
        expectFailure(ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_HTML_VALUE)
                        .body("<html>502 Bad Gateway</html>")
                        .build(),
                ErrorCode.DEPENDENCY_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE);
    }

    private static final String USER_UID = "6f1d2a4e-8c3b-4a7f-9e2d-1b5c7a9f0e33";

    @Test
    @DisplayName("given Keycloak answers 5xx to the create, then the outcome is unknown and the client still gets 503")
    void createAnswered5xxIsOutcomeUnknown() {
        // given
        KeycloakClient client = clientWithAdminToken(
                request -> Mono.just(error(HttpStatus.BAD_GATEWAY, ADMIN_BODY.formatted("boom"))));

        // when, then
        expectOutcomeUnknown(client, ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Test
    @DisplayName("given the create gets no answer, then the outcome is unknown")
    void createWithoutAnswerIsOutcomeUnknown() {
        // given
        KeycloakClient client = clientWithAdminToken(request -> Mono.error(new SocketTimeoutException("Read timed out")));

        // when, then
        expectOutcomeUnknown(client, ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Test
    @DisplayName("given Keycloak answers 201 without Location, then the outcome is unknown and the client gets 500")
    void createdWithoutLocationIsOutcomeUnknown() {
        // given
        KeycloakClient client = clientWithAdminToken(
                request -> Mono.just(ClientResponse.create(HttpStatus.CREATED).build()));

        // when, then
        expectOutcomeUnknown(client, ErrorCode.INTERNAL_ERROR);
    }

    @Test
    @DisplayName("given the email is taken, then the create is a plain refusal and nothing has to be looked up")
    void takenEmailIsARefusal() {
        // given
        KeycloakClient client = clientWithAdminToken(
                request -> Mono.just(error(HttpStatus.CONFLICT, ADMIN_BODY.formatted("User exists with same email"))));

        // when, then
        expectKnownFailure(createAccount(client), ErrorCode.USER_ALREADY_EXISTS);
    }

    @Test
    @DisplayName("given the admin token cannot be had, then the create was never sent and the outcome is known")
    void missingAdminTokenIsNotOutcomeUnknown() {
        // given
        AtomicInteger creates = new AtomicInteger();
        WebClient webClient = WebClient.builder()
                .baseUrl(PROPERTIES.baseUrl())
                .exchangeFunction(request -> isTokenRequest(request)
                        ? Mono.just(ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE).build())
                        : Mono.fromSupplier(() -> {
                            creates.incrementAndGet();
                            return ClientResponse.create(HttpStatus.CREATED).build();
                        }))
                .build();
        KeycloakClient client = new KeycloakClient(webClient, PROPERTIES, new AuthMetrics(new SimpleMeterRegistry()));

        // when, then
        expectKnownFailure(createAccount(client), ErrorCode.DEPENDENCY_UNAVAILABLE);
        assertThat(creates).hasValue(0);
    }

    @Test
    @DisplayName("given two accounts come back, when looking up by user_uid, then only the one carrying it is taken")
    void findsTheAccountCarryingTheUserUid() {
        // given
        AtomicReference<String> query = new AtomicReference<>();
        KeycloakClient client = clientWithAdminToken(request -> {
            query.set(request.url().getQuery());
            return Mono.just(json("""
                    [{"id":"other","attributes":{"user_uid":["11111111-1111-1111-1111-111111111111"]}},
                     {"id":"ours","attributes":{"user_uid":["%s"]}}]
                    """.formatted(USER_UID)));
        });

        // when, then
        StepVerifier.create(client.findAccountIdByUserUid(USER_UID)).expectNext("ours").verifyComplete();
        assertThat(query.get()).isEqualTo("q=user_uid:" + USER_UID);
    }

    @Test
    @DisplayName("given no account carries the user_uid, when looking it up, then nothing comes back")
    void findsNothingWithoutTheUserUid() {
        // given
        KeycloakClient client = clientWithAdminToken(request -> Mono.just(json("[]")));

        // when, then
        StepVerifier.create(client.findAccountIdByUserUid(USER_UID)).verifyComplete();
    }

    private static void expectOutcomeUnknown(KeycloakClient client, ErrorCode clientError) {
        StepVerifier.create(createAccount(client))
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(KeycloakAccountOutcomeUnknownException.class);
                    assertThat(((ApiException) error).getErrorCode()).isEqualTo(clientError);
                })
                .verify();
    }

    private static void expectKnownFailure(Mono<String> call, ErrorCode expected) {
        StepVerifier.create(call)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isNotInstanceOf(KeycloakAccountOutcomeUnknownException.class);
                    assertThat(((ApiException) error).getErrorCode()).isEqualTo(expected);
                })
                .verify();
    }

    private static Mono<String> createAccount(KeycloakClient client) {
        return client.createAccount("user@dezxxx.com", "Ivan", "Ivanov", USER_UID);
    }

    private static KeycloakClient clientWithAdminToken(Function<ClientRequest, Mono<ClientResponse>> adminApi) {
        WebClient webClient = WebClient.builder()
                .baseUrl(PROPERTIES.baseUrl())
                .exchangeFunction(request -> isTokenRequest(request)
                        ? Mono.just(json(tokenBody("admin-token", 300)))
                        : adminApi.apply(request))
                .build();
        return new KeycloakClient(webClient, PROPERTIES, new AuthMetrics(new SimpleMeterRegistry()));
    }

    private static boolean isTokenRequest(ClientRequest request) {
        return request.url().getPath().equals(PROPERTIES.tokenUri());
    }

    private static void expectFailure(ClientResponse failure, ErrorCode expected, HttpStatus expectedStatus) {
        WebClient webClient = WebClient.builder()
                .baseUrl(PROPERTIES.baseUrl())
                .exchangeFunction(request -> Mono.just(failure))
                .build();
        KeycloakClient client = new KeycloakClient(webClient, PROPERTIES, new AuthMetrics(new SimpleMeterRegistry()));

        StepVerifier.create(client.login("user@dezxxx.com", "password"))
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(ApiException.class);
                    ErrorCode actual = ((ApiException) error).getErrorCode();
                    assertThat(actual).isEqualTo(expected);
                    assertThat(actual.getStatus()).isEqualTo(expectedStatus);
                })
                .verify();
    }

    private static ClientResponse error(HttpStatus status, String body) {
        return ClientResponse.create(status)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(body)
                .build();
    }

    private static KeycloakClient clientAnswering(AtomicInteger calls, String body) {
        WebClient webClient = WebClient.builder()
                .baseUrl(PROPERTIES.baseUrl())
                .exchangeFunction(request -> {
                    calls.incrementAndGet();
                    return Mono.just(json(body));
                })
                .build();
        return new KeycloakClient(webClient, PROPERTIES, new AuthMetrics(new SimpleMeterRegistry()));
    }

    private static ClientResponse json(String body) {
        return ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(body)
                .build();
    }

    private static String tokenBody(String accessToken, long expiresIn) {
        return "{\"access_token\":\"" + accessToken + "\",\"expires_in\":" + expiresIn
                + ",\"token_type\":\"Bearer\"}";
    }
}
