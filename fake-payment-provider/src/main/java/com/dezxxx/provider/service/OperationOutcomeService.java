package com.dezxxx.provider.service;

import com.dezxxx.provider.api.model.StatusUpdateDto;
import com.dezxxx.provider.entity.Operation;
import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.Payout;
import com.dezxxx.provider.entity.Transaction;
import com.dezxxx.provider.entity.Webhook;
import com.dezxxx.provider.entity.WebhookDirection;
import com.dezxxx.provider.entity.WebhookEventType;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.mapper.OperationMapper;
import com.dezxxx.provider.metrics.ProviderMetrics;
import com.dezxxx.provider.repository.PayoutRepository;
import com.dezxxx.provider.repository.TransactionRepository;
import com.dezxxx.provider.repository.WebhookRepository;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class OperationOutcomeService {

    private final TransactionRepository transactionRepository;
    private final PayoutRepository payoutRepository;
    private final WebhookRepository webhookRepository;
    private final OperationMapper operationMapper;
    private final ProviderMetrics metrics;

    @Transactional
    public void applyIncomingTransaction(StatusUpdateDto update) {
        Transaction transaction = transactionRepository.findWithLockByUid(update.getUid())
                .orElseThrow(() -> new ProviderException(ErrorCode.NOT_FOUND, "Transaction not found"));
        saveInbound(transaction, WebhookEventType.TRANSACTION, update);
        finishTransaction(transaction, statusOf(update), update.getReason());
    }

    @Transactional
    public void applyIncomingPayout(StatusUpdateDto update) {
        Payout payout = payoutRepository.findWithLockByUid(update.getUid())
                .orElseThrow(() -> new ProviderException(ErrorCode.NOT_FOUND, "Payout not found"));
        saveInbound(payout, WebhookEventType.PAYOUT, update);
        finishPayout(payout, statusOf(update), update.getReason());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void finishTransaction(Transaction transaction, OperationStatus status, String reason) {
        int changed = transactionRepository.finishPending(transaction.getId(), status, OperationStatus.PENDING);
        queueOutboundIfChanged(changed, transaction, WebhookEventType.TRANSACTION, status, reason);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void finishPayout(Payout payout, OperationStatus status, String reason) {
        int changed = payoutRepository.finishPending(payout.getId(), status, OperationStatus.PENDING);
        queueOutboundIfChanged(changed, payout, WebhookEventType.PAYOUT, status, reason);
    }

    private void saveInbound(Operation operation, WebhookEventType type, StatusUpdateDto update) {
        Webhook webhook = newWebhook(operation, WebhookDirection.INBOUND, type);
        webhook.setPayload(operationMapper.toJson(update));
        webhookRepository.save(webhook);
    }

    // the outcome is set once: an operation already SUCCESS or FAILED changes nothing and sends nothing
    private void queueOutboundIfChanged(int changed, Operation operation, WebhookEventType type,
                                        OperationStatus status, String reason) {
        if (changed == 0) {
            log.info("{} {} already has its outcome, {} ignored", type, operation.getUid(), status);
            return;
        }
        Webhook webhook = newWebhook(operation, WebhookDirection.OUTBOUND, type);
        webhook.setPayload(operationMapper.toOutboundPayload(webhook, operation, status, reason, Instant.now()));
        webhook.setNotificationUrl(operation.getNotificationUrl());
        webhook.setNextAttemptAt(Instant.now());
        webhookRepository.save(webhook);
        metrics.operationFinishedAfterCommit(type, status);
        log.info("{} {} finished with {}, webhook queued", type, operation.getUid(), status);
    }

    private static Webhook newWebhook(Operation operation, WebhookDirection direction, WebhookEventType type) {
        Webhook webhook = new Webhook();
        webhook.setMerchant(operation.getMerchant());
        webhook.setDirection(direction);
        webhook.setEventType(type);
        webhook.setEntityId(operation.getId());
        webhook.setEventId(UUID.randomUUID());
        return webhook;
    }

    private static OperationStatus statusOf(StatusUpdateDto update) {
        return OperationStatus.valueOf(update.getStatus().name());
    }
}
