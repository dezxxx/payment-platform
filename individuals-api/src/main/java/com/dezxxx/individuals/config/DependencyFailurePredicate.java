package com.dezxxx.individuals.config;

import com.dezxxx.individuals.util.GatewayErrors;
import java.util.function.Predicate;
import org.springframework.web.reactive.function.client.WebClientResponseException;

// a 4xx and the provider's refusal are answers of a working service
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
