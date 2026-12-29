package com.dezxxx.payment.scheduler;

import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.entity.Payment;
import com.dezxxx.payment.entity.PaymentStatus;
import com.dezxxx.payment.repository.PaymentRepository;
import com.dezxxx.payment.service.PaymentService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

// asks the provider about payments without a final status
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentReconciliationScheduler {

    // keeps the shift within a long
    private static final int MAX_DOUBLINGS = 20;

    private final PaymentRepository paymentRepository;
    private final PaymentService paymentService;
    private final PaymentProperties properties;
    private final TransactionTemplate transactionTemplate;

    @Scheduled(fixedDelayString = "${payment.reconciliation.interval}")
    public void recheckDuePayments() {
        for (Payment payment : takeDueChecks()) {
            try {
                paymentService.recheckAtProvider(payment);
            } catch (RuntimeException ex) {
                log.atError().addKeyValue("transaction_uid", payment.getTransactionUid()).setCause(ex)
                        .log("The check of the payment failed, it waits for its next check: {}", ex.getMessage());
            }
        }
    }

    // the moved next_check_at is the lease: nobody else takes the row until then
    private List<Payment> takeDueChecks() {
        PaymentProperties.Reconciliation reconciliation = properties.reconciliation();
        return transactionTemplate.execute(status -> {
            Instant now = Instant.now();
            List<Payment> due = paymentRepository.lockDueChecks(now, reconciliation.batchSize());
            for (Payment payment : due) {
                Instant nextCheckAt = now.plus(pauseAfterCheck(payment));
                paymentRepository.recordCheck(payment.getPaymentId(), nextCheckAt);
            }
            return due;
        });
    }

    private Duration pauseAfterCheck(Payment payment) {
        PaymentProperties.Reconciliation reconciliation = properties.reconciliation();
        Duration firstPause = payment.getStatus() == PaymentStatus.NEW ? reconciliation.firstCheckDelay()
                : reconciliation.pendingCheckDelay();
        int doublings = Math.min(payment.getCheckAttempts() + 1, MAX_DOUBLINGS);
        Duration pause = firstPause.multipliedBy(1L << doublings);
        return pause.compareTo(reconciliation.maxCheckDelay()) < 0 ? pause : reconciliation.maxCheckDelay();
    }
}
