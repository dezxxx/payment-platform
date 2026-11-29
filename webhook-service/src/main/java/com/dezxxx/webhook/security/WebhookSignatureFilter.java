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

// the signature is over the exact bytes the bank sent, so it is checked before Jackson parses the body;
// the controller then reads the same bytes from CachedBodyRequest
@Slf4j
@RequiredArgsConstructor
public class WebhookSignatureFilter extends OncePerRequestFilter {

    private static final String SIGNATURE_HEADER = "X-Signature";

    private final SignatureVerifier signatureVerifier;
    private final SecurityErrorWriter errorWriter;
    private final WebhookReceiverProperties receiverProperties;
    private final WebhookMetrics metrics;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Optional<byte[]> body = readBodyWithinLimit(request);
        if (body.isEmpty()) {
            log.warn("Webhook {} rejected: body over {}", request.getRequestURI(), receiverProperties.maxBodySize());
            metrics.bodyTooLarge();
            errorWriter.write(response, ErrorCode.VALIDATION_ERROR,
                    "Body is larger than " + receiverProperties.maxBodySize());
            return;
        }

        if (!signatureVerifier.isSignedByBank(body.get(), request.getHeader(SIGNATURE_HEADER))) {
            log.warn("Webhook {} rejected: wrong signature", request.getRequestURI());
            metrics.signatureRejected();
            errorWriter.write(response, ErrorCode.UNAUTHORIZED, "Wrong signature");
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
