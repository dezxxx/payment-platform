package com.dezxxx.individuals.config;

import com.dezxxx.individuals.util.GatewayErrors;
import java.util.function.Predicate;
import org.springframework.web.reactive.function.client.WebClientResponseException;

// a 4xx is an answer of a working service, and so is the provider's refusal payment-service passes on as 502/503:
// neither moves the breaker towards open
public class DependencyFailurePredicate implements Predicate<Throwable> {

    @Override
    public boolean test(Throwable ex) {
        if (ex instanceof WebClientResponseException response) {
            return !response.getStatusCode().is4xxClientError()
                    && !GatewayErrors.PROVIDER_REFUSALS.contains(GatewayErrors.errorCodeOf(response));
        }
        return true;
    }
}
