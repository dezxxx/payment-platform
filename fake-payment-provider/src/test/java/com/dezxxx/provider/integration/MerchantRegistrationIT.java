package com.dezxxx.provider.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.MerchantRequestDto;
import com.dezxxx.provider.crypto.WebhookSecretEncryptor;
import com.dezxxx.provider.integration.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;

@DisplayName("Merchant registration and Basic Auth")
class MerchantRegistrationIT extends IntegrationTest {

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private WebhookSecretEncryptor webhookSecretEncryptor;

    @Test
    @DisplayName("given the bank admin, when registering a merchant, then 201 with the credentials once; the DB keeps a BCrypt hash and an AES-GCM cipher, never the plain secrets")
    void registersMerchantWithHashedAndEncryptedSecrets() {
        // when
        MerchantCredentialsDto credentials = register("shop-1");

        // then
        assertThat(credentials.getMerchantId()).startsWith("m_");
        assertThat(credentials.getSecretKey()).startsWith("sk_");
        assertThat(credentials.getWebhookSecret()).startsWith("whsec_");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT name, secret_key_hash, webhook_secret_encrypted FROM merchants WHERE login = ?",
                credentials.getMerchantId());
        assertThat(row.get("name")).isEqualTo("shop-1");
        String hash = (String) row.get("secret_key_hash");
        assertThat(hash).isNotEqualTo(credentials.getSecretKey());
        assertThat(passwordEncoder.matches(credentials.getSecretKey(), hash)).isTrue();
        byte[] cipher = (byte[]) row.get("webhook_secret_encrypted");
        assertThat(new String(cipher, StandardCharsets.ISO_8859_1))
                .doesNotContain(credentials.getWebhookSecret());
        assertThat(webhookSecretEncryptor.decrypt(cipher)).isEqualTo(credentials.getWebhookSecret());
    }

    @Test
    @DisplayName("given a registered merchant, when calling the API with the returned login and key, then it is let in")
    void letsMerchantInWithReturnedKey() {
        // given
        MerchantCredentialsDto credentials = register("shop-1");

        // when, then
        asMerchant(credentials).get().uri("/api/v1/transactions")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("given a wrong admin password, when registering, then 401 UNAUTHORIZED with a Basic challenge and nothing stored")
    void refusesWrongAdminPassword() {
        // when, then
        withBasicAuth(ADMIN_USER, "wrong").post().uri("/api/v1/merchants")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new MerchantRequestDto("shop-1"))
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals("WWW-Authenticate", "Basic realm=\"fake-payment-provider\"")
                .expectBody()
                .jsonPath("$.error").isEqualTo("UNAUTHORIZED");
        assertThat(countMerchants()).isZero();
    }

    @Test
    @DisplayName("given no credentials, when registering, then 401 UNAUTHORIZED")
    void refusesAnonymousRegistration() {
        // when, then
        client.post().uri("/api/v1/merchants")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new MerchantRequestDto("shop-1"))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("given a merchant, when it registers another merchant, then 403 FORBIDDEN: only the admin registers")
    void refusesRegistrationByMerchant() {
        // given
        MerchantCredentialsDto credentials = register("shop-1");

        // when, then
        asMerchant(credentials).post().uri("/api/v1/merchants")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new MerchantRequestDto("shop-2"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.error").isEqualTo("FORBIDDEN");
        assertThat(countMerchants()).isEqualTo(1);
    }

    @Test
    @DisplayName("given the admin, when calling the merchant API, then 403 FORBIDDEN: the admin has no operations")
    void refusesAdminOnMerchantApi() {
        // when, then
        asAdmin().get().uri("/api/v1/transactions")
                .exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("given an empty name, when registering, then 400 VALIDATION_ERROR naming the field")
    void refusesEmptyName() {
        // when, then
        asAdmin().post().uri("/api/v1/merchants")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"name\":\"\"}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR")
                .jsonPath("$.message").value(message -> assertThat((String) message).startsWith("name:"));
    }

    @Test
    @DisplayName("given a merchant with a wrong key, when calling the API, then 401 UNAUTHORIZED")
    void refusesWrongMerchantKey() {
        // given
        MerchantCredentialsDto credentials = register("shop-1");

        // when, then
        withBasicAuth(credentials.getMerchantId(), "sk_wrong").get().uri("/api/v1/transactions")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    private int countMerchants() {
        return jdbc.queryForObject("SELECT count(*) FROM merchants", Integer.class);
    }
}
