package com.dezxxx.webhook.config;

import com.dezxxx.transaction.event.DepositRequested;
import com.dezxxx.transaction.event.EventTopics;
import com.dezxxx.transaction.event.TrustedEvents;
import com.dezxxx.transaction.event.WithdrawalRequested;
import com.dezxxx.webhook.adapter.FakePaymentProviderAdapter;
import com.dezxxx.webhook.exception.BankOutcomeUnknownException;
import com.dezxxx.webhook.exception.BankUnavailableException;
import com.dezxxx.webhook.exception.OutcomeNotPublishedException;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.transaction.TransactionException;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
@EnableConfigurationProperties(BankRetryProperties.class)
public class KafkaConfig {

    public static final String DLT_SUFFIX = "-dlt";

    private static final FixedBackOff NO_RETRIES = new FixedBackOff(0, 0);

    static {
        TrustedEvents.trust();
    }

    // the requested topics belong to transaction-service; the dead letters of this consumer belong here
    @Bean
    public KafkaAdmin.NewTopics deadLetterTopics() {
        return new KafkaAdmin.NewTopics(
                TopicBuilder.name(EventTopics.DEPOSIT_REQUESTED + DLT_SUFFIX).partitions(1).replicas(1).build(),
                TopicBuilder.name(EventTopics.WITHDRAWAL_REQUESTED + DLT_SUFFIX).partitions(1).replicas(1).build());
    }

    // the error handler seeks back and redelivers after each pause, so Kafka waits one pause and one call,
    // never the whole series; the partition waits until the series ends
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaTemplate,
                                                 BankRetryProperties properties,
                                                 FakePaymentProviderAdapter fakePaymentProviderAdapter,
                                                 WebhookMetrics metrics) {
        DeadLetterPublishingRecoverer deadLetters = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (consumerRecord, exception) -> new TopicPartition(consumerRecord.topic() + DLT_SUFFIX, -1));
        // counted after the publish: a failed publish throws, the message is retried and not counted twice
        ConsumerRecordRecoverer deadLetterAndCount = (consumerRecord, exception) -> {
            deadLetters.accept(consumerRecord, exception);
            metrics.deadLettered(consumerRecord.topic());
        };
        // the default back-off must allow retries: with no retries the handler goes straight to the recoverer
        // and never asks backOffFor; the default itself is never used, backOffFor answers for every exception
        DefaultErrorHandler errorHandler = new DefaultErrorHandler((consumerRecord, exception) ->
                finishAfterRetries(consumerRecord, exception, fakePaymentProviderAdapter, deadLetterAndCount),
                new FixedBackOff(0, 1));
        errorHandler.setBackOffFunction((consumerRecord, exception) -> backOffFor(exception, properties));
        return errorHandler;
    }

    // decision 11: nothing created → short growing pauses; outcome unknown, Kafka or the database down → the same request
    // again for a long time, then the dead letter; anything else will not heal by itself
    private static BackOff backOffFor(Exception exception, BankRetryProperties properties) {
        if (causedBy(exception, BankUnavailableException.class)) {
            BankRetryProperties.Unavailable unavailable = properties.unavailable();
            ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(unavailable.maxAttempts());
            backOff.setInitialInterval(unavailable.firstDelay().toMillis());
            backOff.setMultiplier(2);
            backOff.setMaxInterval(unavailable.maxDelay().toMillis());
            return backOff;
        }
        if (causedBy(exception, BankOutcomeUnknownException.class)
                || causedBy(exception, OutcomeNotPublishedException.class)
                || isDatabaseUnavailable(exception)) {
            BankRetryProperties.UnknownOutcome unknown = properties.unknownOutcome();
            return new FixedBackOff(unknown.delay().toMillis(), unknown.maxAttempts());
        }
        return NO_RETRIES;
    }

    // the decision is taken from the provider_calls row: FAILED only when no call may have reached the bank;
    // the database unavailable here throws, nothing is published and the message is read again
    private static void finishAfterRetries(ConsumerRecord<?, ?> consumerRecord, Exception exception,
                                           FakePaymentProviderAdapter adapter,
                                           ConsumerRecordRecoverer deadLetterAndCount) {
        switch (consumerRecord.value()) {
            case DepositRequested event when adapter.providerSurelyCreatedNothing(event.getTransactionId()) ->
                    adapter.failDepositAsBankUnavailable(event);
            case WithdrawalRequested event when adapter.providerSurelyCreatedNothing(event.getTransactionId()) ->
                    adapter.failWithdrawalAsBankUnavailable(event);
            case DepositRequested event ->
                    deadLetterAndMark(consumerRecord, exception, event.getTransactionId(), adapter, deadLetterAndCount);
            case WithdrawalRequested event ->
                    deadLetterAndMark(consumerRecord, exception, event.getTransactionId(), adapter, deadLetterAndCount);
            case null, default -> deadLetterAndCount.accept(consumerRecord, exception);
        }
    }

    private static void deadLetterAndMark(ConsumerRecord<?, ?> consumerRecord, Exception exception, UUID transactionId,
                                          FakePaymentProviderAdapter adapter,
                                          ConsumerRecordRecoverer deadLetterAndCount) {
        deadLetterAndCount.accept(consumerRecord, exception);
        adapter.markDeadLettered(transactionId);
    }

    // a lost connection fails the DB transaction before any SQL runs, so it is not a DataAccessException
    private static boolean isDatabaseUnavailable(Exception exception) {
        return causedBy(exception, DataAccessException.class) || causedBy(exception, TransactionException.class);
    }

    // the listener's exception arrives wrapped in ListenerExecutionFailedException
    private static boolean causedBy(Throwable exception, Class<? extends Throwable> type) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
