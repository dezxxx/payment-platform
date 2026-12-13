package com.dezxxx.webhook.unit.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.config.WebhookReceiverProperties.ProviderSettings;
import com.dezxxx.webhook.exception.ErrorCode;
import com.dezxxx.webhook.security.SignatureVerifier;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

@DisplayName("SignatureVerifier: HMAC-SHA256 of \"timestamp.body\" and the ±5 minute window")
class SignatureVerifierTest {

    public static final String SECRET = "whsec_platform";

    public static final byte[] BODY = "{\"eventId\":\"e\"}".getBytes(StandardCharsets.UTF_8);

    public static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");

    public static final WebhookReceiverProperties PROPERTIES = new WebhookReceiverProperties(DataSize.ofBytes(64),
            Duration.ofMinutes(5), Map.of("fake-payment-provider", new ProviderSettings(SECRET)));

    private final SignatureVerifier verifier = new SignatureVerifier(PROPERTIES, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    @DisplayName("given the provider's signature of \"timestamp.body\" sent now, when verifying, then no refusal")
    void acceptsValidSignature() {
        // given
        String timestamp = String.valueOf(NOW.getEpochSecond());

        // when, then
        assertThat(verifier.findRefusal(BODY, timestamp, providerSignature(timestamp, BODY), SECRET)).isEmpty();
    }

    @Test
    @DisplayName("given a valid signature sent 5 minutes ago or 5 minutes ahead, when verifying, then no refusal: the window holds both ways")
    void acceptsEdgesOfWindow() {
        // given
        String past = String.valueOf(NOW.minusSeconds(300).getEpochSecond());
        String future = String.valueOf(NOW.plusSeconds(300).getEpochSecond());

        // when, then
        assertThat(verifier.findRefusal(BODY, past, providerSignature(past, BODY), SECRET)).isEmpty();
        assertThat(verifier.findRefusal(BODY, future, providerSignature(future, BODY), SECRET)).isEmpty();
    }

    @Test
    @DisplayName("given a valid signature sent 301 s ago or 301 s ahead, when verifying, then TIMESTAMP_OUT_OF_RANGE")
    void refusesOutsideWindow() {
        // given
        String past = String.valueOf(NOW.minusSeconds(301).getEpochSecond());
        String future = String.valueOf(NOW.plusSeconds(301).getEpochSecond());

        // when, then
        assertThat(verifier.findRefusal(BODY, past, providerSignature(past, BODY), SECRET))
                .contains(ErrorCode.TIMESTAMP_OUT_OF_RANGE);
        assertThat(verifier.findRefusal(BODY, future, providerSignature(future, BODY), SECRET))
                .contains(ErrorCode.TIMESTAMP_OUT_OF_RANGE);
    }

    @Test
    @DisplayName("given another secret, a changed body, a changed timestamp or an upper-case signature, when verifying, then SIGNATURE_INVALID")
    void refusesWrongSignatures() {
        // given
        String timestamp = String.valueOf(NOW.getEpochSecond());
        String signature = providerSignature(timestamp, BODY);
        byte[] changed = "{\"eventId\":\"f\"}".getBytes(StandardCharsets.UTF_8);

        // when, then
        assertThat(verifier.findRefusal(BODY, timestamp, signature, "another")).contains(ErrorCode.SIGNATURE_INVALID);
        assertThat(verifier.findRefusal(changed, timestamp, signature, SECRET)).contains(ErrorCode.SIGNATURE_INVALID);
        assertThat(verifier.findRefusal(BODY, String.valueOf(NOW.getEpochSecond() + 1), signature, SECRET))
                .contains(ErrorCode.SIGNATURE_INVALID);
        assertThat(verifier.findRefusal(BODY, timestamp, signature.toUpperCase(), SECRET))
                .contains(ErrorCode.SIGNATURE_INVALID);
    }

    @Test
    @DisplayName("given a missing header, a timestamp that is not a number or too long for a long, when verifying, then SIGNATURE_INVALID")
    void refusesBrokenHeaders() {
        // given
        String timestamp = String.valueOf(NOW.getEpochSecond());
        String signature = providerSignature(timestamp, BODY);

        // when, then
        assertThat(verifier.findRefusal(BODY, null, signature, SECRET)).contains(ErrorCode.SIGNATURE_INVALID);
        assertThat(verifier.findRefusal(BODY, timestamp, null, SECRET)).contains(ErrorCode.SIGNATURE_INVALID);
        assertThat(verifier.findRefusal(BODY, "12ab", signature, SECRET)).contains(ErrorCode.SIGNATURE_INVALID);
        assertThat(verifier.findRefusal(BODY, "-1", signature, SECRET)).contains(ErrorCode.SIGNATURE_INVALID);
        assertThat(verifier.findRefusal(BODY, "9".repeat(19), signature, SECRET)).contains(ErrorCode.SIGNATURE_INVALID);
    }

    // the provider's side of the signature, written apart from SignatureVerifier so a mistake there is caught
    public static String providerSignature(String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
            byte[] signed = new byte[prefix.length + body.length];
            System.arraycopy(prefix, 0, signed, 0, prefix.length);
            System.arraycopy(body, 0, signed, prefix.length, body.length);
            return HexFormat.of().formatHex(mac.doFinal(signed));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
