package com.dezxxx.webhook.adapter;

import com.dezxxx.event.EventTopics;
import com.dezxxx.provider.client.model.StatusUpdateDto;
import com.dezxxx.webhook.exception.OutcomeNotPublishedException;
import com.dezxxx.webhook.kafka.OutcomeKafkaProducer;
import com.dezxxx.webhook.mapper.FakePaymentProviderMapper;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.ProviderWebhookRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

// the only place that knows the provider's notification: it becomes the platform's PaymentStatusUpdated
@Service
@RequiredArgsConstructor
public class FakePaymentProviderAdapter {

    private final FakePaymentProviderMapper mapper;
    private final OutcomeKafkaProducer outcomeKafkaProducer;
    private final ProviderWebhookRepository providerWebhookRepository;
    private final WebhookMetrics metrics;

    public void publishTransactionOutcome(Long webhookId, StatusUpdateDto update) {
        publishOutcome(webhookId, update, WebhookMetrics.DEPOSIT);
    }

    public void publishPayoutOutcome(Long webhookId, StatusUpdateDto update) {
        publishOutcome(webhookId, update, WebhookMetrics.WITHDRAWAL);
    }

    // the row first: a notification that Kafka did not take is still in provider_webhooks with its paymentKey
    private void publishOutcome(Long webhookId, StatusUpdateDto update, String operation) {
        UUID paymentKey = mapper.paymentKeyOf(update);
        providerWebhookRepository.recordParsed(webhookId, paymentKey, update.getId(), update.getStatus().name());
        try {
            outcomeKafkaProducer.sendAndAwaitAck(EventTopics.PAYMENT_STATUS_UPDATED, paymentKey,
                    mapper.toPaymentStatusUpdated(update));
        } catch (OutcomeNotPublishedException ex) {
            metrics.notPublished(operation);
            throw ex;
        }
        metrics.published(operation, update.getStatus().name());
    }
}
