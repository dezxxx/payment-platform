package com.dezxxx.individuals.service;

import com.dezxxx.individuals.gateway.payment.PaymentClient;
import com.dezxxx.individuals.gateway.person.PersonClient;
import com.dezxxx.individuals.util.CurrentUser;
import com.dezxxx.payment.client.model.PaymentMethodDto;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

// the client never sends a country: it comes from the user's address in person-service
@Service
@RequiredArgsConstructor
public class PaymentMethodService {

    private final PersonClient personClient;
    private final PaymentClient paymentClient;

    public Mono<List<PaymentMethodDto>> getPaymentMethods(Jwt jwt, String currencyCode) {
        return CurrentUser.userUid(jwt)
                .flatMap(personClient::findCountry)
                .flatMap(country -> paymentClient.getPaymentMethods(currencyCode, country));
    }
}
