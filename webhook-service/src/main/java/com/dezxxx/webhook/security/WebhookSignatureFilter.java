package com.dezxxx.webhook.security;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.exception.ErrorCode;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;

// the signature is over the exact bytes the provider sent, so it is checked before anything parses the body;
// the controller then reads the same bytes from CachedBodyRequest. A refused request is not stored
@Slf4j
@RequiredArgsConstructor
public class WebhookSignatureFilter extends OncePerRequestFilter {

    public static final String WEBHOOKS_PATH = "/api/v1/webhooks/";

    private static final String TIMESTAMP_HEADER = "X-Webhook-Timestamp";

    private static final String SIGNATURE_HEADER = "X-Webhook-Signature";

    private final SignatureVerifier signatureVerifier;
    private final SecurityErrorWriter errorWriter;
    private final WebhookReceiverProperties receiverProperties;
    private final WebhookMetrics metrics;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String provider = request.getRequestURI().substring(WEBHOOKS_PATH.length());
        Optional<String> secret = receiverProperties.webhookSecretOf(provider);
        if (secret.isEmpty()) {
            log.warn("Webhook to {} refused: no settings for this provider", request.getRequestURI());
            errorWriter.write(request, response, ErrorCode.PROVIDER_NOT_FOUND);
            return;
        }

        Optional<byte[]> body = readBodyWithinLimit(request);
        if (body.isEmpty()) {
            log.warn("Webhook of {} refused: body over {}", provider, receiverProperties.maxBodySize());
            metrics.rejected(provider, WebhookMetrics.CAUSE_SIZE);
            errorWriter.write(request, response, ErrorCode.PAYLOAD_TOO_LARGE);
            return;
        }

        Optional<ErrorCode> refusal = signatureVerifier.findRefusal(body.get(), request.getHeader(TIMESTAMP_HEADER),
                request.getHeader(SIGNATURE_HEADER), secret.get());
        if (refusal.isPresent()) {
            log.warn("Webhook of {} refused: {}", provider, refusal.get());
            metrics.rejected(provider, refusal.get() == ErrorCode.TIMESTAMP_OUT_OF_RANGE
                    ? WebhookMetrics.CAUSE_TIMESTAMP
                    : WebhookMetrics.CAUSE_SIGNATURE);
            errorWriter.write(request, response, refusal.get());
            return;
        }
        filterChain.doFilter(new CachedBodyRequest(request, body.get()), response);
    }

    private Optional<byte[]> readBodyWithinLimit(HttpServletRequest request) throws IOException {
        int limit = (int) receiverProperties.maxBodySize().toBytes();
        if (request.getContentLengthLong() > limit) {
            return Optional.empty();
        }
        byte[] body = request.getInputStream().readNBytes(limit + 1);
        return body.length > limit ? Optional.empty() : Optional.of(body);
    }
}
