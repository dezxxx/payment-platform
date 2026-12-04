package com.dezxxx.provider.unit.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dezxxx.provider.config.EncryptionProperties;
import com.dezxxx.provider.crypto.WebhookSecretEncryptor;
import com.dezxxx.provider.exception.SecretDecryptionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("WebhookSecretEncryptor: AES-GCM of the merchant's webhook secret")
class WebhookSecretEncryptorTest {

    private static final String SALT = "0123456789abcdef0123456789abcdef";

    private static final String SECRET = "whsec_merchant-webhook-secret";

    private final WebhookSecretEncryptor encryptor =
            new WebhookSecretEncryptor(new EncryptionProperties("encryption-password", SALT));

    @Test
    @DisplayName("given a secret, when encrypting and decrypting, then the same secret comes back")
    void decryptsWhatItEncrypted() {
        // when
        byte[] cipher = encryptor.encrypt(SECRET);

        // then
        assertThat(encryptor.decrypt(cipher)).isEqualTo(SECRET);
    }

    @Test
    @DisplayName("given the same secret twice, when encrypting, then two different ciphers: a fresh nonce every time")
    void usesFreshNonce() {
        // when
        byte[] first = encryptor.encrypt(SECRET);
        byte[] second = encryptor.encrypt(SECRET);

        // then
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    @DisplayName("given a cipher made with another password, when decrypting, then SecretDecryptionException naming the cause")
    void refusesCipherOfAnotherPassword() {
        // given
        byte[] cipher = new WebhookSecretEncryptor(new EncryptionProperties("another-password", SALT)).encrypt(SECRET);

        // when, then
        assertThatThrownBy(() -> encryptor.decrypt(cipher))
                .isInstanceOf(SecretDecryptionException.class)
                .hasMessageContaining("password or salt has changed");
    }

    @Test
    @DisplayName("given a changed cipher byte, when decrypting, then SecretDecryptionException: GCM checks integrity")
    void refusesTamperedCipher() {
        // given
        byte[] cipher = encryptor.encrypt(SECRET);
        cipher[cipher.length - 1] ^= 1;

        // when, then
        assertThatThrownBy(() -> encryptor.decrypt(cipher)).isInstanceOf(SecretDecryptionException.class);
    }
}
