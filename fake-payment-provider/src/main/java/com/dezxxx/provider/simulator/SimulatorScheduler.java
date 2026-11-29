package com.dezxxx.provider.simulator;

import com.dezxxx.provider.config.SimulatorProperties;
import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.PaymentMethod;
import com.dezxxx.provider.repository.PayoutRepository;
import com.dezxxx.provider.repository.TransactionRepository;
import com.dezxxx.provider.service.OperationOutcomeService;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// stands for the payment network: an accepted operation gets SUCCESS once its method's delay has passed
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(SimulatorProperties.class)
public class SimulatorScheduler {

    private final TransactionRepository transactionRepository;
    private final PayoutRepository payoutRepository;
    private final PaymentMethodRules paymentMethodRules;
    private final OperationOutcomeService operationOutcomeService;
    private final SimulatorProperties properties;

    @Scheduled(fixedDelayString = "${provider.simulator.interval}")
    @Transactional
    public void finishDueOperations() {
        Instant now = Instant.now();
        finishDueTransactions(now);
        finishDuePayouts(now);
    }

    private void finishDueTransactions(Instant now) {
        for (PaymentMethod method : PaymentMethod.values()) {
            Instant createdBefore = now.minus(paymentMethodRules.delayOf(method));
            transactionRepository.lockPendingCreatedBefore(method.name(), createdBefore, properties.batchSize())
                    .forEach(transaction -> operationOutcomeService.finishTransaction(transaction, OperationStatus.SUCCESS, null));
        }
    }

    private void finishDuePayouts(Instant now) {
        Instant createdBefore = now.minus(paymentMethodRules.delayOf(PaymentMethodRules.PAYOUT_METHOD));
        payoutRepository.lockPendingCreatedBefore(createdBefore, properties.batchSize())
                .forEach(payout -> operationOutcomeService.finishPayout(payout, OperationStatus.SUCCESS, null));
    }
}
