package com.dezxxx.webhook.repository;

import com.dezxxx.webhook.entity.ProviderCall;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

// every write is its own short DB transaction: the provider is never called with a DB transaction open
public interface ProviderCallRepository extends JpaRepository<ProviderCall, UUID> {

    // only NOT_REACHED, REFUSED and FAILED_UNAVAILABLE prove the provider created nothing; any other row may have
    // reached it (ACCEPTED, CALLING, UNKNOWN, DEAD_LETTERED), so the flag is set and never goes back
    @Transactional
    @Modifying
    @Query(value = """
            INSERT INTO provider_calls (transaction_id, operation, request, status, attempts)
            VALUES (:transactionId, :operation, CAST(:request AS jsonb), 'CALLING', 1)
            ON CONFLICT (transaction_id) DO UPDATE SET
                provider_may_have_created = provider_calls.provider_may_have_created
                                            OR provider_calls.status NOT IN ('NOT_REACHED', 'REFUSED', 'FAILED_UNAVAILABLE'),
                status = 'CALLING',
                attempts = provider_calls.attempts + 1,
                updated_at = now()
            """, nativeQuery = true)
    int startCall(UUID transactionId, String operation, String request);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_calls
            SET status = 'ACCEPTED', provider_operation_id = :providerOperationId, updated_at = now()
            WHERE transaction_id = :transactionId
            """, nativeQuery = true)
    int markAccepted(UUID transactionId, UUID providerOperationId);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_calls
            SET status = 'REFUSED', last_error = :lastError, updated_at = now()
            WHERE transaction_id = :transactionId
            """, nativeQuery = true)
    int markRefused(UUID transactionId, String lastError);

    // this attempt did not reach the provider, but an earlier one may have
    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_calls
            SET status = CASE WHEN provider_may_have_created THEN 'UNKNOWN' ELSE 'NOT_REACHED' END,
                last_error = :lastError, updated_at = now()
            WHERE transaction_id = :transactionId
            """, nativeQuery = true)
    int markNotReached(UUID transactionId, String lastError);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_calls
            SET status = 'UNKNOWN', provider_may_have_created = true, last_error = :lastError, updated_at = now()
            WHERE transaction_id = :transactionId
            """, nativeQuery = true)
    int markOutcomeUnknown(UUID transactionId, String lastError);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_calls
            SET status = 'FAILED_UNAVAILABLE', updated_at = now()
            WHERE transaction_id = :transactionId
            """, nativeQuery = true)
    int markFailedAsUnavailable(UUID transactionId);

    @Transactional
    @Modifying
    @Query(value = """
            UPDATE provider_calls
            SET status = 'DEAD_LETTERED', updated_at = now()
            WHERE transaction_id = :transactionId
            """, nativeQuery = true)
    int markDeadLettered(UUID transactionId);
}
