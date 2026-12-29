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

    // Avro 1.12 builds only the classes it trusts
    static {
        String eventPackage = PaymentStatusUpdated.class.getPackageName();
        ClassSecurityValidator.setGlobal(ClassSecurityValidator.composite(ClassSecurityValidator.getGlobal(),
                type -> type.getPackageName().equals(eventPackage)));
    }

    @Bean
    public KafkaAdmin.NewTopics deadLetterTopic(PaymentProperties properties) {
        return new KafkaAdmin.NewTopics(
                TopicBuilder.name(properties.kafka().deadLetterTopic()).partitions(1).replicas(1).build());
    }

    // retried with a pause, then the DLT; what a retry cannot fix goes to the DLT at once
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaTemplate,
                                                 PaymentProperties properties, PaymentMetrics paymentMetrics) {
        PaymentProperties.Kafka kafka = properties.kafka();
        DeadLetterPublishingRecoverer deadLetters = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (consumerRecord, exception) -> new TopicPartition(kafka.deadLetterTopic(), -1));
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(kafka.retryAttempts());
        backOff.setInitialInterval(kafka.retryFirstDelay().toMillis());
        backOff.setMultiplier(2);
        // counted after the publish, so a retry is not counted twice
        DefaultErrorHandler errorHandler = new DefaultErrorHandler((consumerRecord, exception) -> {
            deadLetters.accept(consumerRecord, exception);
            paymentMetrics.deadLettered(consumerRecord.topic());
        }, backOff);
        errorHandler.addNotRetryableExceptions(PaymentServiceException.class);
        return errorHandler;
    }
}
