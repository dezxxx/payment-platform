package com.dezxxx.transaction.config;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.transaction.exception.TransactionServiceException;
import com.dezxxx.transaction.metrics.TransactionMetrics;
import org.apache.avro.util.ClassSecurityValidator;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
@EnableScheduling
@EnableConfigurationProperties({KafkaEventProperties.class, OutboxProperties.class, RecoveryProperties.class})
public class KafkaConfig {

    // the dead letters of this consumer group; payment-service reads the same topic and keeps its own
    public static final String PAYMENT_STATUS_UPDATED_DLT =
            EventTopics.PAYMENT_STATUS_UPDATED + ".transaction-service.dlt";

    // Avro 1.12 builds from a schema only the classes it trusts; the event package joins its defaults
    static {
        String outcomePackage = PaymentStatusUpdated.class.getPackageName();
        ClassSecurityValidator.setGlobal(ClassSecurityValidator.composite(ClassSecurityValidator.getGlobal(),
                type -> type.getPackageName().equals(outcomePackage)));
    }

    // the final statuses of deposits and withdrawals: this service publishes them, so it creates the topic
    @Bean
    public NewTopic transactionStatusChanged(KafkaEventProperties properties) {
        return TopicBuilder.name(EventTopics.TRANSACTION_STATUS_CHANGED).partitions(properties.partitions()).replicas(1)
                .build();
    }

    // the outcome topic itself belongs to its publisher
    @Bean
    public NewTopic paymentStatusUpdatedDeadLetters(KafkaEventProperties properties) {
        return TopicBuilder.name(PAYMENT_STATUS_UPDATED_DLT).partitions(properties.partitions()).replicas(1).build();
    }

    // a failure (a shard that is down) is retried with a pause; when the retries run out the message goes
    // to the DLT. A TransactionServiceException (an unknown transactionUid, another externalId) and a message
    // that cannot be deserialized go there at once: retrying would not help and would hold the partition
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaTemplate,
                                                 KafkaEventProperties properties,
                                                 TransactionMetrics transactionMetrics) {
        DeadLetterPublishingRecoverer deadLetters = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (consumerRecord, exception) -> new TopicPartition(PAYMENT_STATUS_UPDATED_DLT, -1));
        FixedBackOff backOff = new FixedBackOff(properties.retryInterval().toMillis(), properties.retryAttempts());
        // counted after the publish: a failed publish throws, the message is retried and not counted twice
        DefaultErrorHandler errorHandler = new DefaultErrorHandler((consumerRecord, exception) -> {
            deadLetters.accept(consumerRecord, exception);
            transactionMetrics.deadLettered(consumerRecord.topic());
        }, backOff);
        errorHandler.addNotRetryableExceptions(TransactionServiceException.class);
        return errorHandler;
    }
}
