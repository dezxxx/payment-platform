package com.dezxxx.payment.rest;

import com.dezxxx.payment.api.PaymentsApi;
import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.api.model.PaymentDto;
import com.dezxxx.payment.api.model.PaymentMethodDto;
import com.dezxxx.payment.service.PaymentCreationResult;
import com.dezxxx.payment.service.PaymentService;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class PaymentRestControllerV1 implements PaymentsApi {

    private final PaymentService paymentService;

    @Override
    public ResponseEntity<List<PaymentMethodDto>> getPaymentMethods(String currency, String country) {
        return ResponseEntity.ok(paymentService.findPaymentMethods(currency, country));
    }

    @Override
    public ResponseEntity<PaymentDto> createPayment(CreatePaymentRequestDto createPaymentRequestDto) {
        PaymentCreationResult result = paymentService.create(createPaymentRequestDto);
        HttpStatus status = switch (result.kind()) {
            case CREATED -> HttpStatus.CREATED;
            case EXISTING -> HttpStatus.OK;
            case OUTCOME_UNKNOWN -> HttpStatus.ACCEPTED;
        };
        return ResponseEntity.status(status).body(result.payment());
    }

    @Override
    public ResponseEntity<PaymentDto> getPaymentByTransactionUid(UUID transactionUid) {
        return ResponseEntity.ok(paymentService.findPayment(transactionUid));
    }
}
