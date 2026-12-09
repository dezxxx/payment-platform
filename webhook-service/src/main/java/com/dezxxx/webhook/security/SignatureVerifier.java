package com.dezxxx.webhook.security;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.exception.SignatureVerificationException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

// the bank signs the raw body with our webhook secret: HMAC-SHA256, hex in X-Signature
@Component
@RequiredArgsConstructor
public class SignatureVerifier {

    private static final String ALGORITHM = "HmacSHA256";

    private final WebhookReceiverProperties receiverProperties;

    public boolean isSignedByBank(byte[] body, String signature) {
        if (signature == null) {
            return false;
        }
        // constant-time comparison: the response time does not tell how many characters matched
        return MessageDigest.isEqual(expectedSignature(body).getBytes(StandardCharsets.US_ASCII),
                signature.getBytes(StandardCharsets.US_ASCII));
    }

    private String expectedSignature(byte[] body) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(receiverProperties.webhookSecret().getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException ex) {
            throw new SignatureVerificationException("Cannot compute HMAC-SHA256 of the webhook body", ex);
        }
    }
}
