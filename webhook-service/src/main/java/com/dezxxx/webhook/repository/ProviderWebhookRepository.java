package com.dezxxx.webhook.repository;

import com.dezxxx.webhook.entity.ProviderWebhook;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface ProviderWebhookRepository extends JpaRepository<ProviderWebhook, Long> {

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_webhooks
            SET transaction_id = :transactionId, provider_operation_id = :providerOperationId, outcome = :outcome
            WHERE id = :id
            """, nativeQuery = true)
    int recordParsed(Long id, UUID transactionId, UUID providerOperationId, String outcome);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_webhooks
            SET response_status = :responseStatus, error = :error, answered_at = now()
            WHERE id = :id
            """, nativeQuery = true)
    int recordAnswer(Long id, int responseStatus, String error);
}
