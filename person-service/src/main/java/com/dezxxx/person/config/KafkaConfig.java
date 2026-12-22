package com.dezxxx.person.config;

import com.dezxxx.event.EventTopics;
import com.dezxxx.event.UserRegistered;
import org.apache.avro.util.ClassSecurityValidator;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.support.LoggingProducerListener;
import org.springframework.kafka.support.ProducerListener;

@Configuration
@EnableConfigurationProperties(KafkaTopicProperties.class)
public class KafkaConfig {

    // without this Avro refuses to create our event classes
    static {
        String eventPackage = UserRegistered.class.getPackageName();
        ClassSecurityValidator.setGlobal(ClassSecurityValidator.composite(ClassSecurityValidator.getGlobal(),
                type -> type.getPackageName().equals(eventPackage)));
    }

    @Bean
    public NewTopic userRegistered(KafkaTopicProperties properties) {
        return TopicBuilder.name(EventTopics.USER_REGISTERED)
                .partitions(properties.partitions())
                .replicas(1)
                .build();
    }

    @Bean
    public ProducerListener<Object, Object> sendErrorLoggerWithoutMessage() {
        LoggingProducerListener<Object, Object> listener = new LoggingProducerListener<>();
        listener.setIncludeContents(false);
        return listener;
    }
}
