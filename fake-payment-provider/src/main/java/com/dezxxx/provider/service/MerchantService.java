package com.dezxxx.provider.service;

import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.MerchantRequestDto;
import com.dezxxx.provider.crypto.WebhookSecretEncryptor;
import com.dezxxx.provider.entity.Merchant;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.repository.MerchantRepository;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class MerchantService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private final MerchantRepository merchantRepository;
    private final PasswordEncoder passwordEncoder;
    private final WebhookSecretEncryptor webhookSecretEncryptor;

    @Transactional
    public MerchantCredentialsDto register(MerchantRequestDto request) {
        MerchantCredentialsDto credentials = generateCredentials();
        merchantRepository.save(newMerchant(request.getName(), credentials));
        log.info("Merchant registered, login={}", credentials.getMerchantId());
        return credentials;
    }

    public Merchant getAuthenticatedMerchant() {
        String login = SecurityContextHolder.getContext().getAuthentication().getName();
        return merchantRepository.findByLogin(login)
                .orElseThrow(() -> new ProviderException(ErrorCode.UNAUTHORIZED, "Unknown merchant"));
    }

    private MerchantCredentialsDto generateCredentials() {
        String login = "m_" + HEX.formatHex(randomBytes(8));
        String secretKey = "sk_" + BASE64_URL.encodeToString(randomBytes(32));
        String webhookSecret = "whsec_" + BASE64_URL.encodeToString(randomBytes(32));
        return new MerchantCredentialsDto(login, secretKey, webhookSecret);
    }

    private Merchant newMerchant(String name, MerchantCredentialsDto credentials) {
        Merchant merchant = new Merchant();
        merchant.setLogin(credentials.getMerchantId());
        merchant.setSecretKeyHash(passwordEncoder.encode(credentials.getSecretKey()));
        merchant.setWebhookSecretEncrypted(webhookSecretEncryptor.encrypt(credentials.getWebhookSecret()));
        merchant.setName(name);
        return merchant;
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
