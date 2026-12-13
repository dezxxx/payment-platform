package com.dezxxx.webhook.repository;

import com.dezxxx.webhook.entity.ProviderCallback;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface ProviderCallbackRepository extends JpaRepository<ProviderCallback, UUID> {

    // the unique (provider, provider_event_id) decides a repeat, two requests at once included: 0 rows = stored already
    @Modifying
    @Query(value = """
            INSERT INTO provider_callbacks (uid, provider, provider_event_id, type, provider_payment_id, payment_key,
                                            status, reason, occurred_at, payload)
            VALUES (gen_random_uuid(), :#{#callback.provider}, :#{#callback.providerEventId}, :#{#callback.type},
                    :#{#callback.providerPaymentId}, :#{#callback.paymentKey}, :#{#callback.status},
                    :#{#callback.reason}, :#{#callback.occurredAt}, :#{#callback.payload})
            ON CONFLICT (provider, provider_event_id) DO NOTHING
            """, nativeQuery = true)
    int insertIfNewEvent(ProviderCallback callback);
}
