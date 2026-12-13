package com.dezxxx.webhook.rest;

import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.CallbackNotUnderstoodException;
import com.dezxxx.webhook.service.ProviderCallbackService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// hand-written: the body stays bytes, they are what the signature was checked over and what is stored.
// WebhookSignatureFilter has already answered 404, 413 and 401; 200 goes back only after the COMMIT
@RestController
@RequiredArgsConstructor
public class ProviderCallbackRestControllerV1 {

    private final FakePaymentProviderAdapter fakePaymentProviderAdapter;
    private final ProviderCallbackService providerCallbackService;

    @PostMapping("/api/v1/webhooks/{provider}")
    public ResponseEntity<Void> receiveCallback(@PathVariable String provider, @RequestBody byte[] body) {
        try {
            providerCallbackService.saveCallback(fakePaymentProviderAdapter.parse(body), body);
        } catch (CallbackNotUnderstoodException ex) {
            providerCallbackService.saveUnknownCallback(provider, ex.getCallbackCause(), ex.getMessage(), body);
        }
        return ResponseEntity.ok().build();
    }
}
