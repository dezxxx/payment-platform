package com.dezxxx.provider.repository;

import com.dezxxx.provider.entity.Merchant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MerchantRepository extends JpaRepository<Merchant, Long> {

    Optional<Merchant> findByLogin(String login);
}
