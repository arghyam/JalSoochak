package org.arghyam.jalsoochak.tenant.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class KafkaProducer {

    private static final String TOPIC = "tenant-service-topic";

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    public void sendMessage(String message) {
        log.info("Publishing message to topic [{}]: {}", TOPIC, message);
        kafkaTemplate.send(TOPIC, message);
    }

    /**
     * Serializes {@code event} to JSON and publishes it to the given topic.
     */
    public void publishJson(String topic, Object event) {
        publishJson(topic, null, event);
    }

    /**
     * Serializes {@code event} to JSON and publishes it to the given topic under {@code key}, so every
     * event for the same key lands on the same partition in order. A {@code null} key is unkeyed.
     *
     * <p>A send can fail before the record is queued. When the failure is this record's own (it is too
     * large, or cannot be serialized), it is logged and the event skipped, so a caller looping over
     * recipients carries on with the rest. Any other synchronous failure is rethrown: a broker that
     * cannot be reached within {@code max.block.ms} would fail every later send too, each after the same
     * wait, so the caller's run stops instead. Failures after the record is queued are reported
     * asynchronously, through {@link PublishFailureListener}.</p>
     */
    public void publishJson(String topic, String key, Object event) {
        String json;
        try {
            json = objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize event for topic [{}]: {}", topic, e.getMessage(), e);
            throw new RuntimeException("Failed to serialize Kafka event", e);
        }
        log.debug("Publishing event to topic [{}]: {}", topic, json);
        try {
            if (key == null) {
                kafkaTemplate.send(topic, json);
            } else {
                kafkaTemplate.send(topic, key, json);
            }
        } catch (RuntimeException e) {
            if (!isRecordsOwnFailure(e)) {
                throw e;
            }
            // The cause names sizes and settings, never the record: a NUDGE payload holds a phone number.
            log.error("[Kafka] Publish to topic [{}] failed for this event only; skipped it", topic, e);
        }
    }

    /** Whether a synchronous send failure comes from the record itself, so no later record shares it. */
    private static boolean isRecordsOwnFailure(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof RecordTooLargeException || t instanceof SerializationException) {
                return true;
            }
        }
        return false;
    }
}
