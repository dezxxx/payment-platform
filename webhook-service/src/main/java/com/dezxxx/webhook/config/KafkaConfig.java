package com.dezxxx.webhook.config;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.PaymentStatusUpdated;
import org.apache.avro.util.ClassSecurityValidator;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
@EnableConfigurationProperties(KafkaTopicProperties.class)
public class KafkaConfig {

    // Avro 1.12 builds from a schema only the classes it trusts, the serializer too; the event package joins its defaults
    static {
        String eventPackage = PaymentStatusUpdated.class.getPackageName();
        ClassSecurityValidator.setGlobal(ClassSecurityValidator.composite(ClassSecurityValidator.getGlobal(),
                type -> type.getPackageName().equals(eventPackage)));
    }

    // the topic belongs to its publisher; payment-service and transaction-service read it in their own groups
    @Bean
    public NewTopic paymentStatusUpdated(KafkaTopicProperties properties) {
        return TopicBuilder.name(EventTopics.PAYMENT_STATUS_UPDATED)
                .partitions(properties.partitions())
                .replicas(1)
                .build();
    }
}
