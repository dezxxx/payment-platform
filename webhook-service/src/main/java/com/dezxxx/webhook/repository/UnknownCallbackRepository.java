package com.dezxxx.webhook.repository;

import com.dezxxx.webhook.entity.UnknownCallback;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UnknownCallbackRepository extends JpaRepository<UnknownCallback, UUID> {
}
