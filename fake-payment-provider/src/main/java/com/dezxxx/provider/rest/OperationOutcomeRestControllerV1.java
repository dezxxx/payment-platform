package com.dezxxx.provider.rest;

import com.dezxxx.provider.api.WebhooksApi;
import com.dezxxx.provider.api.model.StatusUpdateDto;
import com.dezxxx.provider.service.OperationOutcomeService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

// the signature is already checked by WebhookSignatureFilter before the request gets here
@RestController
@RequiredArgsConstructor
public class OperationOutcomeRestControllerV1 implements WebhooksApi {

    private final OperationOutcomeService operationOutcomeService;

    @Override
    public ResponseEntity<Void> receiveTransactionStatus(String xSignature, StatusUpdateDto statusUpdateDto) {
        operationOutcomeService.applyIncomingTransaction(statusUpdateDto);
        return ResponseEntity.ok().build();
    }

    @Override
    public ResponseEntity<Void> receivePayoutStatus(String xSignature, StatusUpdateDto statusUpdateDto) {
        operationOutcomeService.applyIncomingPayout(statusUpdateDto);
        return ResponseEntity.ok().build();
    }
}
