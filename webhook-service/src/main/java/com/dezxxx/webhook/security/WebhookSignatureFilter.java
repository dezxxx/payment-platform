package com.dezxxx.webhook.security;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.entity.ProviderWebhook;
import com.dezxxx.webhook.exception.ErrorCode;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.ProviderWebhookRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

// the signature is over the exact bytes the bank sent, so it is checked before Jackson parses the body;
// the controller then reads the same bytes from CachedBodyRequest;
// every webhook, a rejected one too, is a row in provider_webhooks before anything else happens
@Slf4j
@RequiredArgsConstructor
public class WebhookSignatureFilter extends OncePerRequestFilter {

    public static final String WEBHOOK_ID = "webhook.providerWebhookId";

    public static final String ANSWER_ERROR = "webhook.answerError";

    private static final String SIGNATURE_HEADER = "X-Signature";

    private static final int PATH_MAX_LENGTH = 50;

    private static final int SIGNATURE_MAX_LENGTH = 128;

    private static final int ERROR_MAX_LENGTH = 500;

    private final SignatureVerifier signatureVerifier;
    private final SecurityErrorWriter errorWriter;
    private final WebhookReceiverProperties receiverProperties;
    private final WebhookMetrics metrics;
    private final ProviderWebhookRepository providerWebhookRepository;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Optional<byte[]> body = readBodyWithinLimit(request);
        String signature = request.getHeader(SIGNATURE_HEADER);
        boolean signedByBank = body.isPresent() && signatureVerifier.isSignedByBank(body.get(), signature);

        Optional<Long> webhookId = recordReceived(request, body, signature, signedByBank);
        if (webhookId.isEmpty()) {
            errorWriter.write(response, ErrorCode.SERVICE_UNAVAILABLE, "The webhook was not recorded, send it again");
            return;
        }

        if (body.isEmpty()) {
            log.warn("Webhook {} rejected: body over {}", request.getRequestURI(), receiverProperties.maxBodySize());
            metrics.bodyTooLarge();
            reject(response, webhookId.get(), ErrorCode.VALIDATION_ERROR,
                    "Body is larger than " + receiverProperties.maxBodySize());
            return;
        }

        if (!signedByBank) {
            log.warn("Webhook {} rejected: wrong signature", request.getRequestURI());
            metrics.signatureRejected();
            reject(response, webhookId.get(), ErrorCode.UNAUTHORIZED, "Wrong signature");
            return;
        }
        request.setAttribute(WEBHOOK_ID, webhookId.get());
        filterChain.doFilter(new CachedBodyRequest(request, body.get()), response);
        recordAnswer(webhookId.get(), response.getStatus(), (String) request.getAttribute(ANSWER_ERROR));
    }

    private Optional<byte[]> readBodyWithinLimit(HttpServletRequest request) throws IOException {
        int limit = (int) receiverProperties.maxBodySize().toBytes();
        if (request.getContentLengthLong() > limit) {
            return Optional.empty();
        }
        byte[] body = request.getInputStream().readNBytes(limit + 1);
        return body.length > limit ? Optional.empty() : Optional.of(body);
    }

    // without the row nothing is published: the bank gets 503 and sends the webhook again
    private Optional<Long> recordReceived(HttpServletRequest request, Optional<byte[]> body, String signature,
                                          boolean signedByBank) {
        ProviderWebhook webhook = new ProviderWebhook();
        webhook.setPath(limited(request.getRequestURI(), PATH_MAX_LENGTH));
        webhook.setBody(body.map(WebhookSignatureFilter::storableText).orElse(null));
        webhook.setSignature(signature == null ? null : limited(signature, SIGNATURE_MAX_LENGTH));
        webhook.setSignatureValid(signedByBank);
        try {
            return Optional.of(providerWebhookRepository.save(webhook).getId());
        } catch (DataAccessException | TransactionException ex) {
            log.error("Webhook {} not recorded, answered 503", request.getRequestURI(), ex);
            return Optional.empty();
        }
    }

    private void reject(HttpServletResponse response, Long webhookId, ErrorCode code, String message)
            throws IOException {
        errorWriter.write(response, code, message);
        recordAnswer(webhookId, code.getStatus().value(), message);
    }

    // the answer is already given: a lost row only loses the journal entry, never the outcome
    private void recordAnswer(Long webhookId, int responseStatus, String error) {
        try {
            providerWebhookRepository.recordAnswer(webhookId, responseStatus,
                    error == null ? null : limited(error, ERROR_MAX_LENGTH));
        } catch (DataAccessException | TransactionException ex) {
            log.error("Answer {} to webhook {} not recorded", responseStatus, webhookId, ex);
        }
    }

    // PostgreSQL text cannot hold the zero character
    private static String storableText(byte[] body) {
        return new String(body, StandardCharsets.UTF_8).replace('\u0000', '�');
    }

    private static String limited(String text, int maxLength) {
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
