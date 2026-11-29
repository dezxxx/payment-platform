package com.dezxxx.webhook.adapter;

import com.dezxxx.provider.client.api.PayoutsApi;
import com.dezxxx.provider.client.api.TransactionsApi;
import com.dezxxx.provider.client.model.PayoutRequestDto;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.exception.BankOutcomeUnknownException;
import com.dezxxx.webhook.exception.BankUnavailableException;
import com.dezxxx.webhook.kafka.OutcomeKafkaProducer;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.ConnectException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.avro.specific.SpecificRecord;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

// the only place that knows the bank: platform events become bank calls, bank answers become platform events
@Slf4j
@Service
@RequiredArgsConstructor
public class FakePaymentProviderAdapter {

    static final String PROVIDER_UNAVAILABLE = "PROVIDER_UNAVAILABLE: the bank did not accept the request";

    private final TransactionsApi transactionsApi;
    private final PayoutsApi payoutsApi;
    private final FakePaymentProviderMapper mapper;
    private final OutcomeKafkaProducer outcomeKafkaProducer;
    private final CircuitBreaker bankCircuitBreaker;
    private final WebhookMetrics metrics;

    // transactions whose earlier call got 5xx or a timeout: the bank may have created them, so they never end
    // as PROVIDER_UNAVAILABLE; kept in memory only, a restart in the middle of such a series loses the mark
    private final Set<UUID> outcomeUnknown = ConcurrentHashMap.newKeySet();

    public void requestDeposit(DepositRequested event) {
        TransactionRequestDto request = mapper.toTransactionRequest(event);
        callBank(WebhookMetrics.DEPOSIT, event.getTransactionId(), () -> transactionsApi.createTransaction(request),
                reason -> publishDepositFailed(event, reason));
    }

    public void requestWithdrawal(WithdrawalRequested event) {
        PayoutRequestDto request = mapper.toPayoutRequest(event);
        callBank(WebhookMetrics.WITHDRAWAL, event.getTransactionId(), () -> payoutsApi.createPayout(request),
                reason -> publishWithdrawalFailed(event, reason));
    }

    // the retries are over and the bank surely created nothing: the operation ends, a withdrawal returns the money
    public void failDepositAsBankUnavailable(DepositRequested event) {
        log.error("Deposit {} failed: the bank stayed unavailable", event.getTransactionId());
        publishDepositFailed(event, PROVIDER_UNAVAILABLE);
        metrics.failedAsBankUnavailable(WebhookMetrics.DEPOSIT);
    }

    public void failWithdrawalAsBankUnavailable(WithdrawalRequested event) {
        log.error("Withdrawal {} failed: the bank stayed unavailable", event.getTransactionId());
        publishWithdrawalFailed(event, PROVIDER_UNAVAILABLE);
        metrics.failedAsBankUnavailable(WebhookMetrics.WITHDRAWAL);
    }

    public boolean isOutcomeUnknown(UUID transactionId) {
        return outcomeUnknown.contains(transactionId);
    }

    // the retries are over: the operation went to FAILED or to the dead letters, the mark is not needed
    public void forgetOutcome(UUID transactionId) {
        outcomeUnknown.remove(transactionId);
    }

    public void applyTransactionOutcome(StatusUpdateDto update) {
        publishOutcome(update,
                EventTopics.DEPOSIT_COMPLETED, mapper.toDepositCompleted(update),
                EventTopics.DEPOSIT_FAILED, mapper.toDepositFailed(update));
    }

    public void applyPayoutOutcome(StatusUpdateDto update) {
        publishOutcome(update,
                EventTopics.WITHDRAWAL_COMPLETED, mapper.toWithdrawalCompleted(update),
                EventTopics.WITHDRAWAL_FAILED, mapper.toWithdrawalFailed(update));
    }

    // 400 is the bank's decision and ends the operation; every other failure is thrown for the retries;
    // an open breaker means the bank was not called at all
    private void callBank(String operation, UUID transactionId, Runnable bankCall, Consumer<String> publishRefusal) {
        try {
            bankCircuitBreaker.executeRunnable(bankCall);
            outcomeUnknown.remove(transactionId);
            metrics.bankAccepted(operation);
            log.info("Transaction {} accepted by the bank, the outcome comes by webhook", transactionId);
        } catch (HttpClientErrorException.BadRequest ex) {
            outcomeUnknown.remove(transactionId);
            metrics.bankRefused(operation);
            String reason = mapper.toRefusalReason(ex);
            log.info("The bank refused transaction {}: {}", transactionId, reason);
            publishRefusal.accept(reason);
        } catch (CallNotPermittedException ex) {
            throw bankUnavailable(operation, transactionId, ex);
        } catch (HttpClientErrorException.Unauthorized ex) {
            throw bankUnavailable(operation, transactionId, ex);
        } catch (HttpServerErrorException ex) {
            throw bankOutcomeUnknown(operation, transactionId, ex);
        } catch (ResourceAccessException ex) {
            // a refused or timed-out connection never reached the bank; the JDK client reports both as ConnectException
            if (isConnectionNotMade(ex)) {
                throw bankUnavailable(operation, transactionId, ex);
            }
            throw bankOutcomeUnknown(operation, transactionId, ex);
        }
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

    private BankUnavailableException bankUnavailable(String operation, UUID transactionId, Exception cause) {
        log.warn("Transaction {} not taken by the bank, will retry: {}", transactionId, cause.toString());
        metrics.bankUnavailable(operation);
        return new BankUnavailableException(transactionId, cause);
    }

    private BankOutcomeUnknownException bankOutcomeUnknown(String operation, UUID transactionId, Exception cause) {
        log.warn("Bank's answer on transaction {} is unknown, the same request will be sent again: {}",
                transactionId, cause.toString());
        outcomeUnknown.add(transactionId);
        metrics.bankOutcomeUnknown(operation);
        return new BankOutcomeUnknownException(transactionId, cause);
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
}
