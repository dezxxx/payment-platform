package com.dezxxx.provider.security;

import com.dezxxx.provider.config.NetworkProperties;
import com.dezxxx.provider.crypto.WebhookSigner;
import com.dezxxx.provider.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;

@Slf4j
@RequiredArgsConstructor
public class WebhookSignatureFilter extends OncePerRequestFilter {

    private static final String SIGNATURE_HEADER = "X-Signature";

    private final WebhookSigner webhookSigner;
    private final SecurityErrorWriter errorWriter;
    private final NetworkProperties networkProperties;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Optional<byte[]> body = readBodyWithinLimit(request);
        if (body.isEmpty()) {
            log.warn("Webhook {} rejected: body over {}", request.getRequestURI(), networkProperties.maxBodySize());
            errorWriter.write(response, ErrorCode.VALIDATION_ERROR,
                    "Body is larger than " + networkProperties.maxBodySize());
            return;
        }

        String signature = request.getHeader(SIGNATURE_HEADER);
        if (!webhookSigner.matches(networkProperties.webhookSecret(), body.get(), signature)) {
            log.warn("Webhook {} rejected: wrong signature", request.getRequestURI());
            errorWriter.write(response, ErrorCode.UNAUTHORIZED, "Wrong signature");
            return;
        }
        filterChain.doFilter(new CachedBodyRequest(request, body.get()), response);
    }

    private Optional<byte[]> readBodyWithinLimit(HttpServletRequest request) throws IOException {
        int limit = (int) networkProperties.maxBodySize().toBytes();
        if (request.getContentLengthLong() > limit) {
            return Optional.empty();
        }
        byte[] body = request.getInputStream().readNBytes(limit + 1);
        return body.length > limit ? Optional.empty() : Optional.of(body);
    }
}
