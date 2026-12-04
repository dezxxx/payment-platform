package com.dezxxx.provider.service;

import com.dezxxx.provider.config.AdminProperties;
import com.dezxxx.provider.repository.MerchantRepository;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
@EnableConfigurationProperties(AdminProperties.class)
public class AuthService implements UserDetailsService {

    private final MerchantRepository merchantRepository;
    private final UserDetails admin;

    public AuthService(MerchantRepository merchantRepository, AdminProperties adminProperties,
                       PasswordEncoder passwordEncoder) {
        this.merchantRepository = merchantRepository;
        this.admin = User.withUsername(adminProperties.username())
                .password(passwordEncoder.encode(adminProperties.password()))
                .roles("ADMIN")
                .build();
    }

    @Override
    public UserDetails loadUserByUsername(String login) {
        if (admin.getUsername().equals(login)) {
            return User.withUserDetails(admin).build();
        }
        return merchantRepository.findByLogin(login)
                .map(merchant -> User.withUsername(merchant.getLogin())
                        .password(merchant.getSecretKeyHash())
                        .roles("MERCHANT")
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException("Unknown login"));
    }
}
