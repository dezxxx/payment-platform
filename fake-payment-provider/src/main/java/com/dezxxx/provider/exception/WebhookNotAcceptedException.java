package com.dezxxx.provider.exception;

import java.io.Serial;
import java.net.URI;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClientException;

// any answer but 2xx: the receiver did not take the webhook, a redirect included
public class WebhookNotAcceptedException extends RestClientException {

    @Serial
    private static final long serialVersionUID = 1L;

    public WebhookNotAcceptedException(HttpStatusCode status, URI location) {
        super("The receiver answered " + status.value() + (location == null ? "" : ", Location: " + location));
    }
}
