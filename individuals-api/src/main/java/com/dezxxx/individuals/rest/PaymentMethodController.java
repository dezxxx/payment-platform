package com.dezxxx.individuals.rest;

import com.dezxxx.individuals.api.PaymentMethodsApi;
import com.dezxxx.individuals.service.PaymentMethodService;
import com.dezxxx.individuals.util.CurrentUser;
import com.dezxxx.payment.client.model.PaymentMethodDto;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
public class PaymentMethodController implements PaymentMethodsApi {

    private final PaymentMethodService paymentMethodService;

    @Override
    public Mono<ResponseEntity<Flux<PaymentMethodDto>>> getPaymentMethods(String currency, ServerWebExchange exchange) {
        return CurrentUser.jwt(exchange)
                .flatMap(jwt -> paymentMethodService.getPaymentMethods(jwt, currency))
                .map(methods -> ResponseEntity.ok(Flux.fromIterable(methods)));
    }
}
