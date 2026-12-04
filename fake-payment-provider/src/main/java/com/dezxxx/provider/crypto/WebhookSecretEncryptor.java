package com.dezxxx.provider.crypto;

import com.dezxxx.provider.config.EncryptionProperties;
import com.dezxxx.provider.exception.SecretDecryptionException;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.security.crypto.encrypt.BytesEncryptor;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(EncryptionProperties.class)
public class WebhookSecretEncryptor {

    private final BytesEncryptor encryptor;

    public WebhookSecretEncryptor(EncryptionProperties properties) {
        this.encryptor = Encryptors.stronger(properties.password(), properties.salt());
    }
    public byte[] encrypt(String secret) {
        return encryptor.encrypt(secret.getBytes(StandardCharsets.UTF_8));
    }

    public String decrypt(byte[] cipher) {
        try {
            return new String(encryptor.decrypt(cipher), StandardCharsets.UTF_8);
        } catch (IllegalStateException ex) {
            throw new SecretDecryptionException(
                    "Cannot decrypt a merchant's webhook secret: the encryption password or salt has changed", ex);
        }
    }
}
