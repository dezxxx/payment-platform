package com.dezxxx.webhook.unit.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.webhook.config.BankProperties;
import com.dezxxx.webhook.security.SignatureVerifier;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SignatureVerifier: HMAC-SHA256 of the raw body with our webhook secret")
class SignatureVerifierTest {

    // the well-known HMAC-SHA256 example: key "key", this sentence, this hex
    static final String SECRET = "key";
    static final byte[] BODY = "The quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.UTF_8);
    static final String SIGNATURE = "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8";

    private final SignatureVerifier verifier = new SignatureVerifier(new BankProperties("http://bank", "m_shop", "sk",
            SECRET, Duration.ofSeconds(2), Duration.ofSeconds(10), TransactionRequestDto.MethodEnum.CARD));

    @Test
    @DisplayName("given the bank's signature of the body, when verifying, then it is accepted")
    void acceptsBankSignature() {
        // when, then
        assertThat(verifier.isSignedByBank(BODY, SIGNATURE)).isTrue();
    }

    @Test
    @DisplayName("given one changed byte of the body, when verifying, then the signature no longer fits")
    void refusesChangedBody() {
        // given
        byte[] changed = BODY.clone();
        changed[0] = 't';

        // when, then
        assertThat(verifier.isSignedByBank(changed, SIGNATURE)).isFalse();
    }

    @Test
    @DisplayName("given a signature made with another secret, when verifying, then it is refused")
    void refusesAnotherSecret() {
        // given
        String foreign = "0".repeat(64);

        // when, then
        assertThat(verifier.isSignedByBank(BODY, foreign)).isFalse();
    }

    @Test
    @DisplayName("given no X-Signature header, when verifying, then it is refused")
    void refusesMissingSignature() {
        // when, then
        assertThat(verifier.isSignedByBank(BODY, null)).isFalse();
    }
}
