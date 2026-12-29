package com.dezxxx.webhook.rest;

import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.CallbackNotUnderstoodException;
import com.dezxxx.webhook.service.ProviderCallbackService;
import java.io.IOException;
import java.io.InputStream;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

// InputStream, not @RequestBody: the signature is over the exact bytes
@RestController
@RequiredArgsConstructor
public class ProviderCallbackRestControllerV1 {

    private final FakePaymentProviderAdapter fakePaymentProviderAdapter;
    private final ProviderCallbackService providerCallbackService;

    @PostMapping("/api/v1/webhooks/{provider}")
    public ResponseEntity<Void> receiveCallback(@PathVariable String provider,
                                                InputStream signedBody) throws IOException {
        byte[] body = signedBody.readAllBytes();
        try {
            providerCallbackService.saveCallback(fakePaymentProviderAdapter.parse(body), body);
        } catch (CallbackNotUnderstoodException ex) {
            providerCallbackService.saveUnknownCallback(provider, ex.getCallbackCause(), ex.getMessage(), body);
        }
        return ResponseEntity.ok().build();
    }
}
