package com.dezxxx.webhook.kafka;

import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

// the offset is committed only after the adapter returned; a thrown exception goes to KafkaConfig's error handler
@Slf4j
@Component
@RequiredArgsConstructor
@KafkaListener(topics = {EventTopics.DEPOSIT_REQUESTED, EventTopics.WITHDRAWAL_REQUESTED})
public class BankRequestConsumer {

    private final FakePaymentProviderAdapter fakePaymentProviderAdapter;

    @KafkaHandler
    public void onDepositRequested(DepositRequested event) {
        log.info("DepositRequested for transaction {}", event.getTransactionId());
        fakePaymentProviderAdapter.requestDeposit(event);
    }

    @KafkaHandler
    public void onWithdrawalRequested(WithdrawalRequested event) {
        log.info("WithdrawalRequested for transaction {}", event.getTransactionId());
        fakePaymentProviderAdapter.requestWithdrawal(event);
    }
}
