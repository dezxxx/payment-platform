package com.dezxxx.payment.config;

import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.payment.exception.PaymentServiceException;
import com.dezxxx.payment.metrics.PaymentMetrics;
import org.apache.avro.util.ClassSecurityValidator;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

@Configuration
public class KafkaConfig {

    // Avro 1.12 builds from a schema only the classes it trusts; the event package joins its defaults
    static {
        String eventPackage = PaymentStatusUpdated.class.getPackageName();
        ClassSecurityValidator.setGlobal(ClassSecurityValidator.composite(ClassSecurityValidator.getGlobal(),
                type -> type.getPackageName().equals(eventPackage)));
    }

    // the topic itself belongs to its publisher; the dead letters of this consumer group belong here
    @Bean
    public KafkaAdmin.NewTopics deadLetterTopic(PaymentProperties properties) {
        return new KafkaAdmin.NewTopics(
                TopicBuilder.name(properties.kafka().deadLetterTopic()).partitions(1).replicas(1).build());
    }

    // a failure (the database is down) is retried with a growing pause, then the event goes to the dead letters.
    // An unknown payment or another externalId (PaymentServiceException) and an event that cannot be read
    // go there at once:
    // retrying would not help and would hold the partition
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaTemplate,
                                                 PaymentProperties properties, PaymentMetrics paymentMetrics) {
        PaymentProperties.Kafka kafka = properties.kafka();
        DeadLetterPublishingRecoverer deadLetters = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (consumerRecord, exception) -> new TopicPartition(kafka.deadLetterTopic(), -1));
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(kafka.retryAttempts());
        backOff.setInitialInterval(kafka.retryFirstDelay().toMillis());
        backOff.setMultiplier(2);
        // counted after the publish: a failed publish throws, the event is retried and not counted twice
        DefaultErrorHandler errorHandler = new DefaultErrorHandler((consumerRecord, exception) -> {
            deadLetters.accept(consumerRecord, exception);
            paymentMetrics.deadLettered(consumerRecord.topic());
        }, backOff);
        errorHandler.addNotRetryableExceptions(PaymentServiceException.class);
        return errorHandler;
    }
}
