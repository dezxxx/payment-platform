package com.dezxxx.individuals.scheduler;

import com.dezxxx.individuals.service.TransactionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

// a withdrawal is debited before its payment is created: when payment-service does not answer or refuses later,
// nobody would finish it without this run. fixedDelay waits for the Mono to end, so the runs never overlap
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentRecoveryScheduler {

    private final TransactionService transactionService;

    @Scheduled(initialDelayString = "${individuals.payment-recovery.interval}",
            fixedDelayString = "${individuals.payment-recovery.interval}")
    public Mono<Void> recoverPendingPayments() {
        return Mono.defer(transactionService::recoverPendingPayments)
                .onErrorResume(ex -> {
                    log.warn("The PENDING transactions were not taken, the next run tries again: {}", ex.toString());
                    return Mono.empty();
                });
    }
}
