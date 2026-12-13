package com.dezxxx.payment.scheduler;

import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.entity.Payment;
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

// asks the provider again about payments whose outcome is unknown: 4 checks after 10, 20, 40, 80 s,
// with the first call 5 attempts, as the provider retries its webhooks
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentReconciliationScheduler {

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
                log.atError().addKeyValue("payment_key", payment.getPaymentKey()).setCause(ex)
                        .log("The check of the payment failed, it waits for its next check: {}", ex.getMessage());
            }
        }
    }

    // a short DB transaction: the next check time is written before the call, so the pause is also the lease -
    // another instance does not take the row until then, and a crash leaves it due again after the pause
    private List<Payment> takeDueChecks() {
        PaymentProperties.Reconciliation reconciliation = properties.reconciliation();
        return transactionTemplate.execute(status -> {
            Instant now = Instant.now();
            List<Payment> due = paymentRepository.lockDueChecks(now, reconciliation.maxChecks(),
                    reconciliation.batchSize());
            for (Payment payment : due) {
                Instant nextCheckAt = now.plus(pauseAfter(payment.getCheckAttempts() + 1));
                paymentRepository.recordCheck(payment.getPaymentId(), nextCheckAt);
            }
            return due;
        });
    }

    // after check 1 → 20 s, 2 → 40 s, 3 → 80 s
    private Duration pauseAfter(int checks) {
        return properties.reconciliation().firstCheckDelay().multipliedBy(1L << checks);
    }
}
