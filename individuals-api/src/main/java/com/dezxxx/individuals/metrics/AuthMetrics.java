package com.dezxxx.individuals.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class AuthMetrics {

    private final MeterRegistry registry;

    private final Counter registrations;

    private final Counter registrationSuccesses;

    private final Counter registrationFailures;

    private final Counter logins;

    private final Counter loginFailures;

    private final Counter refreshes;

    private final Timer keycloakRequests;

    private final Timer personServiceRequests;

    private final Timer transactionServiceRequests;

    private final Timer currencyRateServiceRequests;

    private final Timer paymentServiceRequests;

    private final Timer notificationServiceRequests;

    private final Counter compensationsDone;

    private final Counter compensationsFailed;

    public AuthMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.registrations = counter(registry, "auth.registration",
                "Registration attempts, counted when the request starts");
        this.registrationSuccesses = counter(registry, "auth.registration.success",
                "Registrations that ended with a token pair");
        this.registrationFailures = counter(registry, "auth.registration.failure",
                "Registrations that ended with an error, for any reason");
        this.logins = counter(registry, "auth.login", "Login attempts");
        this.loginFailures = counter(registry, "auth.login.failure",
                "Logins Keycloak refused, plus logins it never answered");
        this.refreshes = counter(registry, "auth.refresh", "Token refresh attempts");
        this.keycloakRequests = timer(registry, "external.keycloak.requests",
                "Time spent inside one call to Keycloak, OIDC and Admin alike");
        this.personServiceRequests = timer(registry, "external.person_service.requests",
                "Time spent inside one call to person-service");
        this.transactionServiceRequests = timer(registry, "external.transaction_service.requests",
                "Time spent inside one call to transaction-service");
        this.currencyRateServiceRequests = timer(registry, "external.currency_rate_service.requests",
                "Time spent inside one call to currency-rate-service");
        this.paymentServiceRequests = timer(registry, "external.payment_service.requests",
                "Time spent inside one call to payment-service, the provider call included");
        this.notificationServiceRequests = timer(registry, "external.notification_service.requests",
                "Time spent inside one call to notification-service");
        this.compensationsDone = compensation(registry, "done");
        this.compensationsFailed = compensation(registry, "failed");
    }

    public void registrationStarted() {
        registrations.increment();
    }

    public void registrationSucceeded() {
        registrationSuccesses.increment();
    }

    public void registrationFailed() {
        registrationFailures.increment();
    }

    public void loginStarted() {
        logins.increment();
    }

    public void loginFailed() {
        loginFailures.increment();
    }

    public void compensationDone() {
        compensationsDone.increment();
    }

    // the transaction stays PENDING: support settles it, the TransactionPendingTooLong alert shows it
    public void compensationFailed() {
        compensationsFailed.increment();
    }

    public void refreshStarted() {
        refreshes.increment();
    }

    public <T> Mono<T> timeKeycloak(Mono<T> call) {
        return time(keycloakRequests, call);
    }

    public <T> Mono<T> timePersonService(Mono<T> call) {
        return time(personServiceRequests, call);
    }

    public <T> Mono<T> timeTransactionService(Mono<T> call) {
        return time(transactionServiceRequests, call);
    }

    public <T> Mono<T> timeCurrencyRateService(Mono<T> call) {
        return time(currencyRateServiceRequests, call);
    }

    public <T> Mono<T> timePaymentService(Mono<T> call) {
        return time(paymentServiceRequests, call);
    }

    public <T> Mono<T> timeNotificationService(Mono<T> call) {
        return time(notificationServiceRequests, call);
    }

    // defer: the stopwatch starts on subscribe; doFinally: failed and cancelled calls count too
    private <T> Mono<T> time(Timer timer, Mono<T> call) {
        return Mono.defer(() -> {
            Timer.Sample sample = Timer.start(registry);
            return call.doFinally(signal -> sample.stop(timer));
        });
    }

    private static Counter counter(MeterRegistry registry, String name, String description) {
        return Counter.builder(name).description(description).register(registry);
    }

    private static Counter compensation(MeterRegistry registry, String result) {
        return Counter.builder("individuals.payment.compensation")
                .description("Cancels of a transaction whose payment was not created, by their result")
                .tag("result", result)
                .register(registry);
    }

    private static Timer timer(MeterRegistry registry, String name, String description) {
        return Timer.builder(name).description(description).register(registry);
    }
}
