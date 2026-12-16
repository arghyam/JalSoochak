package org.arghyam.jalsoochak.tenant.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link KafkaProducer}.
 *
 * <p>Verifies JSON serialization, correct topic routing, that serialization
 * failures are wrapped and re-thrown, and which synchronous send failures are
 * skipped rather than re-thrown.</p>
 */
@ExtendWith(MockitoExtension.class)
class KafkaProducerTest {

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    @Mock
    private ObjectMapper objectMapper;

    @InjectMocks
    private KafkaProducer kafkaProducer;

    // ── sendMessage ───────────────────────────────────────────────────────────────

    @Test
    void sendMessage_publishesToDefaultTopic() {
        kafkaProducer.sendMessage("hello");

        verify(kafkaTemplate).send("tenant-service-topic", "hello");
    }

    @Test
    void sendMessage_publishesRawStringWithoutModification() {
        String payload = "{\"key\":\"value\"}";

        kafkaProducer.sendMessage(payload);

        verify(kafkaTemplate).send("tenant-service-topic", payload);
        verifyNoInteractions(objectMapper);
    }

    // ── publishJson ───────────────────────────────────────────────────────────────

    @Test
    void publishJson_withKey_sendsKeyedRecord() throws JsonProcessingException {
        Map<String, Object> event = Map.of("eventType", "NUDGE");
        when(objectMapper.writeValueAsString(event)).thenReturn("{\"eventType\":\"NUDGE\"}");

        kafkaProducer.publishJson("common-topic", "1:77", event);

        verify(kafkaTemplate).send("common-topic", "1:77", "{\"eventType\":\"NUDGE\"}");
    }

    @Test
    void publishJson_withNullKey_sendsUnkeyedRecord() throws JsonProcessingException {
        Map<String, Object> event = Map.of("eventType", "NUDGE");
        when(objectMapper.writeValueAsString(event)).thenReturn("{}");

        kafkaProducer.publishJson("common-topic", null, event);

        verify(kafkaTemplate).send("common-topic", "{}");
    }

    @Test
    void publishJson_serializesEventAndSendsToGivenTopic() throws JsonProcessingException {
        Map<String, Object> event = Map.of("eventType", "TENANT_CREATED", "stateCode", "mp");
        when(objectMapper.writeValueAsString(event)).thenReturn("{\"eventType\":\"TENANT_CREATED\",\"stateCode\":\"mp\"}");

        kafkaProducer.publishJson("tenant-service-topic", event);

        verify(objectMapper).writeValueAsString(event);
        verify(kafkaTemplate).send(eq("tenant-service-topic"),
                eq("{\"eventType\":\"TENANT_CREATED\",\"stateCode\":\"mp\"}"));
    }

    @Test
    void publishJson_sendsToCustomTopic_notDefaultTopic() throws JsonProcessingException {
        when(objectMapper.writeValueAsString(any())).thenReturn("{}");

        kafkaProducer.publishJson("some-other-topic", Map.of());

        verify(kafkaTemplate).send(eq("some-other-topic"), anyString());
        verify(kafkaTemplate, never()).send(eq("tenant-service-topic"), anyString());
    }

    @Test
    void publishJson_throwsRuntimeException_whenSerializationFails() throws JsonProcessingException {
        when(objectMapper.writeValueAsString(any()))
                .thenThrow(new JsonProcessingException("bad json") {});

        assertThatThrownBy(() -> kafkaProducer.publishJson("any-topic", Map.of("bad", new Object())))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to serialize Kafka event");

        verify(kafkaTemplate, never()).send(anyString(), anyString());
    }

    // ── publishJson: a send that fails synchronously ─────────────────────────────

    @Test
    void publishJson_skipsAnEventTooLargeToSend_soTheNextOneStillGoesOut() throws JsonProcessingException {
        when(objectMapper.writeValueAsString(any())).thenReturn("{\"big\":true}", "{}");
        when(kafkaTemplate.send(eq("common-topic"), anyString(), anyString()))
                .thenThrow(new KafkaException("Send failed", new RecordTooLargeException(
                        "The message is 2000000 bytes when serialized which is larger than 1048576")))
                .thenReturn(null);

        assertThatCode(() -> kafkaProducer.publishJson("common-topic", "1:77", Map.of("eventType", "ESCALATION")))
                .doesNotThrowAnyException();
        kafkaProducer.publishJson("common-topic", "1:78", Map.of("eventType", "ESCALATION"));

        verify(kafkaTemplate).send("common-topic", "1:78", "{}");
    }

    @Test
    void publishJson_skipsAnEventThatCannotBeSerialized_whenTheProducerThrowsItUnwrapped()
            throws JsonProcessingException {
        when(objectMapper.writeValueAsString(any())).thenReturn("{}");
        when(kafkaTemplate.send(anyString(), anyString())).thenThrow(new SerializationException("cannot serialize"));

        assertThatCode(() -> kafkaProducer.publishJson("common-topic", Map.of("eventType", "DAILY_REPORT_REQUEST")))
                .doesNotThrowAnyException();
    }

    @Test
    void publishJson_rethrows_whenTheBrokerCannotBeReached_soTheRunStops() throws JsonProcessingException {
        when(objectMapper.writeValueAsString(any())).thenReturn("{}");
        KafkaException unreachable = new KafkaException("Send failed",
                new TimeoutException("Topic common-topic not present in metadata after 5000 ms."));
        when(kafkaTemplate.send(anyString(), anyString(), anyString())).thenThrow(unreachable);

        assertThatThrownBy(() -> kafkaProducer.publishJson("common-topic", "1:77", Map.of("eventType", "NUDGE")))
                .isSameAs(unreachable);
    }

    @Test
    void publishJson_rethrows_aSynchronousFailureNotKnownToBeTheRecordsOwn() throws JsonProcessingException {
        when(objectMapper.writeValueAsString(any())).thenReturn("{}");
        RuntimeException noProducer = new org.apache.kafka.common.KafkaException("Failed to construct kafka producer");
        when(kafkaTemplate.send(anyString(), anyString())).thenThrow(noProducer);

        assertThatThrownBy(() -> kafkaProducer.publishJson("tenant-service-topic", Map.of("eventType", "TENANT_CREATED")))
                .isSameAs(noProducer);
    }
}
