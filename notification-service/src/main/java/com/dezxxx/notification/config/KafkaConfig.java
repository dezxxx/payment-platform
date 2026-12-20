package com.dezxxx.notification.config;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.UserRegistered;
import com.dezxxx.notification.metrics.NotificationMetrics;
import org.apache.avro.util.ClassSecurityValidator;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.LoggingProducerListener;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
@EnableConfigurationProperties(KafkaConsumerProperties.class)
public class KafkaConfig {

    private static final String DEAD_LETTER_SUFFIX = ".notification-service.dlt";

    private static final int ANY_PARTITION = -1;

    // without this Avro refuses to create our event classes
    static {
        String eventPackage = UserRegistered.class.getPackageName();
        ClassSecurityValidator.setGlobal(ClassSecurityValidator.composite(ClassSecurityValidator.getGlobal(),
                type -> type.getPackageName().equals(eventPackage)));
    }

    @Bean
    public KafkaAdmin.NewTopics deadLetterTopics(KafkaConsumerProperties properties) {
        return new KafkaAdmin.NewTopics(
                deadLetterTopic(EventTopics.USER_REGISTERED, properties),
                deadLetterTopic(EventTopics.TRANSACTION_STATUS_CHANGED, properties));
    }

    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaTemplate,
                                                 KafkaConsumerProperties properties, NotificationMetrics metrics) {
        DeadLetterPublishingRecoverer deadLetters = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (message, failure) -> new TopicPartition(message.topic() + DEAD_LETTER_SUFFIX, ANY_PARTITION));
        FixedBackOff retries = new FixedBackOff(properties.retryInterval().toMillis(), properties.retryAttempts());
        return new DefaultErrorHandler((message, failure) -> {
            deadLetters.accept(message, failure);
            metrics.deadLettered(message.topic());
        }, retries);
    }

    // the event contains the user's email address
    @Bean
    public ProducerListener<Object, Object> sendErrorLoggerWithoutMessage() {
        LoggingProducerListener<Object, Object> listener = new LoggingProducerListener<>();
        listener.setIncludeContents(false);
        return listener;
    }

    private static NewTopic deadLetterTopic(String topic, KafkaConsumerProperties properties) {
        return TopicBuilder.name(topic + DEAD_LETTER_SUFFIX)
                .partitions(properties.partitions())
                .replicas(1)
                .build();
    }
}
