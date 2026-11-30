package com.dezxxx.webhook.adapter;

import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import com.dezxxx.provider.client.model.PayoutDto;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.provider.client.model.TransactionDto;
import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.entity.ProviderCall;
import com.dezxxx.webhook.entity.ProviderCallStatus;
import com.dezxxx.webhook.entity.ProviderOperation;
import com.dezxxx.webhook.exception.BankOutcomeUnknownException;
import com.dezxxx.webhook.exception.BankUnavailableException;
import com.dezxxx.webhook.exception.ProviderIdempotencyConflictException;
import com.dezxxx.webhook.kafka.OutcomeKafkaProducer;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.ProviderCallRepository;
import com.dezxxx.webhook.repository.ProviderWebhookRepository;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.ConnectException;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.avro.specific.SpecificRecord;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.ObjectMapper;

// the only place that knows the provider: platform events become provider calls, provider answers become
// platform events; every call is written to provider_calls before it is sent, every result after it
@Slf4j
@Service
@RequiredArgsConstructor
public class FakePaymentProviderAdapter {

    static final String PROVIDER_UNAVAILABLE = "PROVIDER_UNAVAILABLE: the bank did not accept the request";

    private static final int LAST_ERROR_MAX_LENGTH = 500;

    private static final Set<ProviderCallStatus> KNOWN_OUTCOMES = EnumSet.of(
            ProviderCallStatus.ACCEPTED, ProviderCallStatus.REFUSED, ProviderCallStatus.FAILED_UNAVAILABLE);

    private final TransactionsApi transactionsApi;
    private final PayoutsApi payoutsApi;
    private final FakePaymentProviderMapper mapper;
    private final OutcomeKafkaProducer outcomeKafkaProducer;
    private final CircuitBreaker bankCircuitBreaker;
    private final WebhookMetrics metrics;
    private final ProviderCallRepository providerCallRepository;
    private final ProviderWebhookRepository providerWebhookRepository;
    private final ObjectMapper objectMapper;

    public void requestDeposit(DepositRequested event) {
        TransactionRequestDto request = mapper.toTransactionRequest(event);
        callBank(ProviderOperation.DEPOSIT, event.getTransactionId(), request,
                () -> providerOperationIdOf(transactionsApi.createTransaction(request), TransactionDto::getId),
                reason -> publishDepositFailed(event, reason));
    }

    public void requestWithdrawal(WithdrawalRequested event) {
        PayoutRequestDto request = mapper.toPayoutRequest(event);
        callBank(ProviderOperation.WITHDRAWAL, event.getTransactionId(), request,
                () -> providerOperationIdOf(payoutsApi.createPayout(request), PayoutDto::getId),
                reason -> publishWithdrawalFailed(event, reason));
    }

    // FAILED_UNAVAILABLE and NOT_REACHED are written only while no call may have reached the provider
    public boolean providerSurelyCreatedNothing(UUID transactionId) {
        return providerCallRepository.findById(transactionId)
                .filter(call -> !call.isProviderMayHaveCreated())
                .map(ProviderCall::getStatus)
                .filter(status -> status == ProviderCallStatus.NOT_REACHED
                        || status == ProviderCallStatus.FAILED_UNAVAILABLE)
                .isPresent();
    }

    // the status goes first: if Kafka then fails, the event is read again and sees FAILED_UNAVAILABLE,
    // so the provider is not called after transaction-service may already have failed the operation
    public void failDepositAsBankUnavailable(DepositRequested event) {
        providerCallRepository.markFailedAsUnavailable(event.getTransactionId());
        log.error("Deposit {} failed: the bank stayed unavailable", event.getTransactionId());
        publishDepositFailed(event, PROVIDER_UNAVAILABLE);
        metrics.failedAsBankUnavailable(WebhookMetrics.DEPOSIT);
    }

    public void failWithdrawalAsBankUnavailable(WithdrawalRequested event) {
        providerCallRepository.markFailedAsUnavailable(event.getTransactionId());
        log.error("Withdrawal {} failed: the bank stayed unavailable", event.getTransactionId());
        publishWithdrawalFailed(event, PROVIDER_UNAVAILABLE);
        metrics.failedAsBankUnavailable(WebhookMetrics.WITHDRAWAL);
    }

    public void markDeadLettered(UUID transactionId) {
        providerCallRepository.markDeadLettered(transactionId);
    }

    public void applyTransactionOutcome(Long webhookId, StatusUpdateDto update) {
        recordParsedWebhook(webhookId, update);
        publishOutcome(update,
                EventTopics.DEPOSIT_COMPLETED, mapper.toDepositCompleted(update),
                EventTopics.DEPOSIT_FAILED, mapper.toDepositFailed(update));
    }

    public void applyPayoutOutcome(Long webhookId, StatusUpdateDto update) {
        recordParsedWebhook(webhookId, update);
        publishOutcome(update,
                EventTopics.WITHDRAWAL_COMPLETED, mapper.toWithdrawalCompleted(update),
                EventTopics.WITHDRAWAL_FAILED, mapper.toWithdrawalFailed(update));
    }

    // 400 is the bank's refusal and ends the operation, except IDEMPOTENCY_CONFLICT: the operation exists, its outcome
    // comes by webhook and support checks it in the dead letters; every other failure is thrown for the retries;
    // an open breaker means the bank was not called at all
    private void callBank(ProviderOperation operation, UUID transactionId, Object request,
                          Supplier<UUID> bankCall, Consumer<String> publishFailure) {
        Optional<ProviderCall> knownOutcome = providerCallRepository.findById(transactionId)
                .filter(call -> KNOWN_OUTCOMES.contains(call.getStatus()));
        if (knownOutcome.isPresent()) {
            answerRepeat(transactionId, knownOutcome.get(), publishFailure);
            return;
        }
        providerCallRepository.startCall(transactionId, operation.name(), objectMapper.writeValueAsString(request));
        String metricTag = metricTagOf(operation);
        try {
            UUID providerOperationId = bankCircuitBreaker.executeSupplier(bankCall);
            providerCallRepository.markAccepted(transactionId, providerOperationId);
            metrics.bankAccepted(metricTag);
            log.info("Transaction {} accepted by the bank, the outcome comes by webhook", transactionId);
        } catch (HttpClientErrorException.BadRequest ex) {
            String reason = mapper.toRefusalReason(ex);
            if (mapper.isIdempotencyConflict(ex)) {
                throw idempotencyConflict(transactionId, reason, ex);
            }
            // the status goes first: if Kafka then fails, the event is read again and the bank refuses again
            providerCallRepository.markRefused(transactionId, limited(reason));
            metrics.bankRefused(metricTag);
            log.info("The bank refused transaction {}: {}", transactionId, reason);
            publishFailure.accept(reason);
        } catch (CallNotPermittedException ex) {
            throw bankUnavailable(metricTag, transactionId, ex);
        } catch (HttpClientErrorException.Unauthorized ex) {
            throw bankUnavailable(metricTag, transactionId, ex);
        } catch (HttpServerErrorException ex) {
            throw bankOutcomeUnknown(metricTag, transactionId, ex);
        } catch (ResourceAccessException ex) {
            // a refused or timed-out connection never reached the bank; the JDK client reports both as ConnectException
            if (isConnectionNotMade(ex)) {
                throw bankUnavailable(metricTag, transactionId, ex);
            }
            throw bankOutcomeUnknown(metricTag, transactionId, ex);
        }
    }

    // a repeated event never calls the bank once the outcome is known: a new call after a refusal could create
    // the operation the platform already failed, and a call after ACCEPTED could end as "bank unavailable"
    private void answerRepeat(UUID transactionId, ProviderCall call, Consumer<String> publishFailure) {
        switch (call.getStatus()) {
            case ACCEPTED -> log.info("Transaction {} is already accepted by the bank, its outcome comes by webhook",
                    transactionId);
            case REFUSED -> {
                log.warn("Transaction {} was already refused by the bank, the refusal is published again", transactionId);
                publishFailure.accept(call.getLastError());
            }
            default -> {
                log.warn("Transaction {} already failed as PROVIDER_UNAVAILABLE, the failure is published again",
                        transactionId);
                publishFailure.accept(PROVIDER_UNAVAILABLE);
            }
        }
    }

    private static <T> UUID providerOperationIdOf(ResponseEntity<T> response, Function<T, UUID> idOf) {
        return Optional.ofNullable(response.getBody()).map(idOf).orElse(null);
    }

    private static String metricTagOf(ProviderOperation operation) {
        return operation == ProviderOperation.DEPOSIT ? WebhookMetrics.DEPOSIT : WebhookMetrics.WITHDRAWAL;
    }

    // the JDK client wraps one more exception inside ConnectException, so the deepest cause is not the one to check
    private static boolean isConnectionNotMade(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException) {
                return true;
            }
        }
        return false;
    }

    private BankUnavailableException bankUnavailable(String metricTag, UUID transactionId, Exception cause) {
        log.warn("Transaction {} not taken by the bank, will retry: {}", transactionId, cause.toString());
        providerCallRepository.markNotReached(transactionId, limited(cause.toString()));
        metrics.bankUnavailable(metricTag);
        return new BankUnavailableException(transactionId, cause);
    }

    private BankOutcomeUnknownException bankOutcomeUnknown(String metricTag, UUID transactionId, Exception cause) {
        log.warn("Bank's answer on transaction {} is unknown, the same request will be sent again: {}",
                transactionId, cause.toString());
        providerCallRepository.markOutcomeUnknown(transactionId, limited(cause.toString()));
        metrics.bankOutcomeUnknown(metricTag);
        return new BankOutcomeUnknownException(transactionId, cause);
    }

    // UNKNOWN with the flag true: after the retries the row sends the event to the dead letters, never to *Failed
    private ProviderIdempotencyConflictException idempotencyConflict(UUID transactionId, String reason, Exception cause) {
        log.error("The bank holds transaction {} with other data, the outcome comes by webhook: {}",
                transactionId, reason);
        providerCallRepository.markOutcomeUnknown(transactionId, limited(reason));
        return new ProviderIdempotencyConflictException(transactionId, reason, cause);
    }

    private void recordParsedWebhook(Long webhookId, StatusUpdateDto update) {
        providerWebhookRepository.recordParsed(webhookId, mapper.transactionIdOf(update), update.getId(),
                update.getStatus().name());
    }

    private void publishOutcome(StatusUpdateDto update, String completedTopic, SpecificRecord completed,
                                String failedTopic, SpecificRecord failed) {
        if (update.getStatus() == StatusUpdateDto.StatusEnum.SUCCESS) {
            outcomeKafkaProducer.sendAndAwaitAck(completedTopic, mapper.transactionIdOf(update), completed);
        } else {
            outcomeKafkaProducer.sendAndAwaitAck(failedTopic, mapper.transactionIdOf(update), failed);
        }
    }

    private void publishDepositFailed(DepositRequested event, String reason) {
        outcomeKafkaProducer.sendAndAwaitAck(EventTopics.DEPOSIT_FAILED, event.getTransactionId(),
                mapper.toDepositFailed(event, reason));
    }

    private void publishWithdrawalFailed(WithdrawalRequested event, String reason) {
        outcomeKafkaProducer.sendAndAwaitAck(EventTopics.WITHDRAWAL_FAILED, event.getTransactionId(),
                mapper.toWithdrawalFailed(event, reason));
    }

    private static String limited(String text) {
        return text.length() <= LAST_ERROR_MAX_LENGTH ? text : text.substring(0, LAST_ERROR_MAX_LENGTH);
    }
}
