package com.dezxxx.payment.rest;

import com.dezxxx.payment.api.PaymentsApi;
import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.api.model.PaymentDto;
import com.dezxxx.payment.api.model.PaymentMethodDto;
import com.dezxxx.payment.api.model.PaymentTypeDto;
import com.dezxxx.payment.exception.ErrorCode;
import com.dezxxx.payment.exception.PaymentServiceException;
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
        requireFieldsOfType(createPaymentRequestDto);
        PaymentCreationResult result = paymentService.create(createPaymentRequestDto);
        HttpStatus status = switch (result.kind()) {
            case CREATED -> HttpStatus.CREATED;
            case EXISTING -> HttpStatus.OK;
            case OUTCOME_UNKNOWN -> HttpStatus.ACCEPTED;
        };
        return ResponseEntity.status(status).body(result.payment());
    }

    @Override
    public ResponseEntity<PaymentDto> getPaymentByPaymentKey(UUID paymentKey) {
        return ResponseEntity.ok(paymentService.findPayment(paymentKey));
    }

    // the one rule the schema cannot express: a deposit has a method and a country, a payout has neither
    private static void requireFieldsOfType(CreatePaymentRequestDto request) {
        boolean hasMethodFields = request.getPaymentMethodId() != null || request.getCountry() != null;
        boolean hasAllMethodFields = request.getPaymentMethodId() != null && request.getCountry() != null;
        boolean deposit = request.getType() == PaymentTypeDto.DEPOSIT;
        if (deposit ? !hasAllMethodFields : hasMethodFields) {
            throw new PaymentServiceException(ErrorCode.VALIDATION_ERROR,
                    "DEPOSIT needs paymentMethodId and country; WITHDRAWAL has neither");
        }
    }
}
