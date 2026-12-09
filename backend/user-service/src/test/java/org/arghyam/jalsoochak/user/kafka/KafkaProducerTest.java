package org.arghyam.jalsoochak.user.kafka;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("KafkaProducer")
class KafkaProducerTest {

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    @Mock
    private ObjectMapper objectMapper;

    @InjectMocks
    private KafkaProducer producer;

    // ── sendMessage ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("sendMessage")
    class SendMessage {

        @Test
        @DisplayName("delegates to kafkaTemplate on the fixed topic")
        void delegatesToKafkaTemplate() {
            producer.sendMessage("hello");
            verify(kafkaTemplate).send("user-service-topic", "hello");
        }
    }

    // ── publishJson ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("publishJson")
    class PublishJson {

        @Test
        @DisplayName("returns true and logs OK when send succeeds with metadata")
        void returnsTrueWhenSendSucceeds() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn("{\"key\":\"value\"}");

            @SuppressWarnings("unchecked")
            SendResult<String, String> sendResult = mock(SendResult.class);
            RecordMetadata meta = new RecordMetadata(new TopicPartition("topic", 0), 0L, 0, 0L, 0, 0);
            when(sendResult.getRecordMetadata()).thenReturn(meta);
            when(kafkaTemplate.send(anyString(), anyString()))
                    .thenReturn(CompletableFuture.completedFuture(sendResult));

            assertThat(producer.publishJson("topic", "payload")).isTrue();
        }

        @Test
        @DisplayName("returns true and logs OK with metadata-unavailable fallback when getRecordMetadata throws")
        void returnsTrueWhenMetadataUnavailable() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn("{}");

            // Completing with null causes NPE on res.getRecordMetadata(), exercising the inner catch
            when(kafkaTemplate.send(anyString(), anyString()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            assertThat(producer.publishJson("topic", "payload")).isTrue();
        }

        @Test
        @DisplayName("returns true and logs error when future completes exceptionally")
        void returnsTrueWhenFutureCompletesExceptionally() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn("{}");
            when(kafkaTemplate.send(anyString(), anyString()))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker unavailable")));

            assertThat(producer.publishJson("topic", "payload")).isTrue();
        }

        @Test
        @DisplayName("returns false when JSON serialization fails")
        void returnsFalseWhenSerializationFails() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any()))
                    .thenThrow(mock(JsonProcessingException.class));

            assertThat(producer.publishJson("topic", "payload")).isFalse();
        }

        @Test
        @DisplayName("returns false when kafkaTemplate.send throws unexpectedly")
        void returnsFalseWhenKafkaSendThrows() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn("{}");
            when(kafkaTemplate.send(anyString(), anyString()))
                    .thenThrow(new RuntimeException("kafka down"));

            assertThat(producer.publishJson("topic", "payload")).isFalse();
        }
    }

    // ── publishJson with a key ────────────────────────────────────────────────

    @Nested
    @DisplayName("publishJson with a key")
    class PublishJsonWithKey {

        @Test
        @DisplayName("sends the record with its key")
        void sendsWithKey() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn("{}");
            when(kafkaTemplate.send("topic", "mp", "{}"))
                    .thenReturn(CompletableFuture.completedFuture(null));

            assertThat(producer.publishJson("topic", "mp", "payload")).isTrue();
            verify(kafkaTemplate).send("topic", "mp", "{}");
        }

        @Test
        @DisplayName("returns false when kafkaTemplate.send throws unexpectedly")
        void returnsFalseWhenKafkaSendThrows() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn("{}");
            when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                    .thenThrow(new RuntimeException("kafka down"));

            assertThat(producer.publishJson("topic", "mp", "payload")).isFalse();
        }
    }

    // ── logging ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("logging")
    class Logging {

        private static final String OTP = "482913";
        private static final String PHONE = "919876543210";
        private static final String OTP_EVENT_JSON =
                "{\"eventType\":\"SEND_LOGIN_OTP\",\"officerPhoneNumber\":\"" + PHONE + "\",\"OTP\":\"" + OTP + "\"}";

        private final Logger logger = (Logger) LoggerFactory.getLogger(KafkaProducer.class);
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        private Level originalLevel;

        @BeforeEach
        void attachAppender() {
            originalLevel = logger.getLevel();
            logger.setLevel(Level.DEBUG);
            appender.start();
            logger.addAppender(appender);
        }

        @AfterEach
        void detachAppender() {
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
        }

        @Test
        @DisplayName("never logs the payload, which can carry a login OTP and phone numbers")
        void neverLogsThePayload() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn(OTP_EVENT_JSON);
            when(kafkaTemplate.send(anyString(), anyString()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            producer.publishJson("common-topic", "event");

            assertThat(appender.list)
                    .isNotEmpty()
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(message -> message.contains(OTP) || message.contains(PHONE));
        }

        @Test
        @DisplayName("never logs the payload of a keyed event")
        void neverLogsTheKeyedPayload() throws JsonProcessingException {
            when(objectMapper.writeValueAsString(any())).thenReturn(OTP_EVENT_JSON);
            when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            producer.publishJson("common-topic", "mp", "event");

            assertThat(appender.list)
                    .isNotEmpty()
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(message -> message.contains(OTP) || message.contains(PHONE));
        }
    }
}
