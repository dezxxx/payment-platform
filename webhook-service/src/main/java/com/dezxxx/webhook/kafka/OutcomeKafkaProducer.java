package com.dezxxx.webhook.kafka;

import com.dezxxx.webhook.config.KafkaSendProperties;
import com.dezxxx.webhook.exception.OutcomeNotPublishedException;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.avro.specific.SpecificRecord;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

// webhook-service keeps no database: the outcome is safe only once Kafka has confirmed it
@Slf4j
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(KafkaSendProperties.class)
public class OutcomeKafkaProducer {

    private final KafkaTemplate<Object, Object> kafkaTemplate;
    private final KafkaSendProperties properties;

    public void sendAndAwaitAck(String topic, UUID transactionId, SpecificRecord outcome) {
        try {
            kafkaTemplate.send(topic, transactionId.toString(), outcome)
                    .get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            log.info("{} of transaction {} confirmed by Kafka", outcome.getSchema().getName(), transactionId);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new OutcomeNotPublishedException(topic, transactionId, ex);
        } catch (ExecutionException | TimeoutException | KafkaException ex) {
            throw new OutcomeNotPublishedException(topic, transactionId, ex);
        }
    }
}
