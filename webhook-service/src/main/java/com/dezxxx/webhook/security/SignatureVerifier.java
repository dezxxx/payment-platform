package com.dezxxx.webhook.security;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.exception.ErrorCode;
import com.dezxxx.webhook.exception.SignatureVerificationException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

// the provider signs "timestamp.body" over the raw bytes with the webhook secret: HMAC-SHA256, lowercase hex
@Component
@RequiredArgsConstructor
public class SignatureVerifier {

    private static final String ALGORITHM = "HmacSHA256";

    // ASCII digits only, at most 18 so the number always fits a long
    private static final Pattern EPOCH_SECONDS = Pattern.compile("\\d{1,18}");

    private final WebhookReceiverProperties receiverProperties;
    private final Clock clock;

    // empty when valid; the window is checked only for a valid signature, so a forged request learns nothing about it
    public Optional<ErrorCode> findRefusal(byte[] body, String timestamp, String signature, String secret) {
        if (timestamp == null || signature == null || !EPOCH_SECONDS.matcher(timestamp).matches()) {
            return Optional.of(ErrorCode.SIGNATURE_INVALID);
        }
        if (!MessageDigest.isEqual(expectedSignature(body, timestamp, secret).getBytes(StandardCharsets.US_ASCII),
                signature.getBytes(StandardCharsets.US_ASCII))) {
            return Optional.of(ErrorCode.SIGNATURE_INVALID);
        }
        long secondsApart = Math.abs(clock.instant().getEpochSecond() - Long.parseLong(timestamp));
        if (secondsApart > receiverProperties.timestampWindow().toSeconds()) {
            return Optional.of(ErrorCode.TIMESTAMP_OUT_OF_RANGE);
        }
        return Optional.empty();
    }

    private static String expectedSignature(byte[] body, String timestamp, String secret) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException ex) {
            throw new SignatureVerificationException("Cannot compute HMAC-SHA256 of the webhook body", ex);
        }
    }
}
