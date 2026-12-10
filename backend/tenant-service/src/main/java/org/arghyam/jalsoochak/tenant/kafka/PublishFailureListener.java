package org.arghyam.jalsoochak.tenant.kafka;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.lang.Nullable;

/**
 * Logs a failed publish at ERROR with its topic and cause, and nothing of the record itself.
 *
 * <p>Replaces Spring Kafka's default {@code LoggingProducerListener}, which logs the key and the start of
 * the payload at ERROR. A NUDGE event's payload starts with the operator's phone number, which may be logged
 * only at DEBUG. The cause is logged in full: Kafka client exceptions name the topic, never the record.
 * Failures are counted by the template's own {@code spring.kafka.template} timer; see
 * {@link KafkaConfig#kafkaTemplate}.</p>
 */
@Slf4j
public class PublishFailureListener implements ProducerListener<String, String> {

    @Override
    public void onError(ProducerRecord<String, String> producerRecord, @Nullable RecordMetadata recordMetadata,
                        Exception exception) {
        // No claim the event was lost: a delivery timeout can expire after the broker wrote the record.
        log.error("[Kafka] Publish to topic [{}] failed", producerRecord.topic(), exception);
    }
}
