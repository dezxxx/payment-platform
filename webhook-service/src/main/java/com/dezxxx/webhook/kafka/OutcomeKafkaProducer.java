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
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

// the notification is answered 200 only once Kafka has confirmed the event; otherwise 503 and the provider repeats it
@Slf4j
@Component
@RequiredArgsConstructor
public class OutcomeKafkaProducer {

    private final KafkaTemplate<Object, Object> kafkaTemplate;
    private final KafkaSendProperties properties;

    public void sendAndAwaitAck(String topic, UUID paymentKey, SpecificRecord outcome) {
        try {
            kafkaTemplate.send(topic, paymentKey.toString(), outcome)
                    .get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            log.info("{} of payment {} confirmed by Kafka", outcome.getSchema().getName(), paymentKey);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new OutcomeNotPublishedException(topic, paymentKey, ex);
        } catch (ExecutionException | TimeoutException | KafkaException ex) {
            throw new OutcomeNotPublishedException(topic, paymentKey, ex);
        }
    }
}
