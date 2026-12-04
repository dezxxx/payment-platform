package com.dezxxx.provider.unit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.dezxxx.provider.config.AdminProperties;
import com.dezxxx.provider.entity.Merchant;
import com.dezxxx.provider.repository.MerchantRepository;
import com.dezxxx.provider.service.AuthService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@ExtendWith(MockitoExtension.class)
@DisplayName("AuthService: who sends the Basic login - the admin or a merchant")
class AuthServiceTest {

    @Mock
    private MerchantRepository merchantRepository;

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(4);

    private AuthService authService;

    @BeforeEach
    void setUp() {
        authService = new AuthService(merchantRepository, new AdminProperties("admin", "admin-password"),
                passwordEncoder);
    }

    @Test
    @DisplayName("given the admin login, when loading, then ROLE_ADMIN with a BCrypt hash of the configured password")
    void loadsAdmin() {
        // when
        UserDetails admin = authService.loadUserByUsername("admin");

        // then
        assertThat(admin.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ADMIN");
        assertThat(passwordEncoder.matches("admin-password", admin.getPassword())).isTrue();
    }

    @Test
    @DisplayName("given a merchant login, when loading, then ROLE_MERCHANT with the stored hash of its secret key")
    void loadsMerchant() {
        // given
        Merchant merchant = new Merchant();
        merchant.setLogin("m_shop");
        merchant.setSecretKeyHash("$2a$04$stored-hash");
        when(merchantRepository.findByLogin("m_shop")).thenReturn(Optional.of(merchant));

        // when
        UserDetails user = authService.loadUserByUsername("m_shop");

        // then
        assertThat(user.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_MERCHANT");
        assertThat(user.getPassword()).isEqualTo("$2a$04$stored-hash");
    }

    @Test
    @DisplayName("given an unknown login, when loading, then UsernameNotFoundException, which Spring Security answers with 401")
    void refusesUnknownLogin() {
        // given
        when(merchantRepository.findByLogin("m_unknown")).thenReturn(Optional.empty());

        // when, then
        assertThatThrownBy(() -> authService.loadUserByUsername("m_unknown"))
                .isInstanceOf(UsernameNotFoundException.class);
    }
}
