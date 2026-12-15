package com.dezxxx.provider.unit.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.crypto.WebhookSigner;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("WebhookSigner: HMAC-SHA256 of the raw body and of \"timestamp.body\"")
class WebhookSignerTest {

    // the RFC 4231 / Wikipedia reference pair: HMAC-SHA256("key", "The quick brown fox jumps over the lazy dog")
    private static final byte[] BODY = "The quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.UTF_8);

    private static final String SIGNATURE = "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8";

    private final WebhookSigner signer = new WebhookSigner();

    @Test
    @DisplayName("given the reference key and text, when signing, then the known lowercase hex")
    void signsAsReferenceHmac() {
        // when
        String signature = signer.sign("key", BODY);

        // then
        assertThat(signature).isEqualTo(SIGNATURE);
    }

    @Test
    @DisplayName("given a timestamp and a body, when signing them together, then the HMAC of \"timestamp.body\" bytes: another timestamp gives another signature")
    void signsTimestampedBody() {
        // given
        byte[] timestampedBody = ("1765400000." + new String(BODY, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);

        // when
        String signature = signer.signTimestampedBody("key", 1765400000L, BODY);

        // then
        assertThat(signature).isEqualTo("133a1a981d200cffbee75bfd2e0da80a517074cc86e2fceb7e33081b2e87ad2b")
                .isEqualTo(signer.sign("key", timestampedBody))
                .isNotEqualTo(signer.signTimestampedBody("key", 1765400001L, BODY))
                .isNotEqualTo(SIGNATURE);
    }

    @Test
    @DisplayName("given the right signature, when matching, then true")
    void matchesRightSignature() {
        // when, then
        assertThat(signer.matches("key", BODY, SIGNATURE)).isTrue();
    }

    @Test
    @DisplayName("given another secret, a changed body, an upper-case or a missing signature, when matching, then false")
    void refusesWrongSignatures() {
        // given
        byte[] changed = "The quick brown fox jumps over the lazy cat".getBytes(StandardCharsets.UTF_8);

        // when, then
        assertThat(signer.matches("another", BODY, SIGNATURE)).isFalse();
        assertThat(signer.matches("key", changed, SIGNATURE)).isFalse();
        assertThat(signer.matches("key", BODY, SIGNATURE.toUpperCase())).isFalse();
        assertThat(signer.matches("key", BODY, null)).isFalse();
    }
}
