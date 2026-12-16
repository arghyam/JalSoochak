package org.arghyam.jalsoochak.message.kafka;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link PublishFailureListener}.
 */
class PublishFailureListenerTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(PublishFailureListener.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    @Test
    void onError_logsTheTopicAndCauseAtError_withoutTheKeyOrPayload() {
        ProducerRecord<String, String> producerRecord = new ProducerRecord<>("welcome-message-dlt", "919876543211",
                "{\"eventType\":\"SEND_WELCOME_MESSAGE_RETRY\",\"phone\":\"919876543210\"}");
        TimeoutException cause =
                new TimeoutException("Topic welcome-message-dlt not present in metadata after 5000 ms.");

        new PublishFailureListener().onError(producerRecord, null, cause);

        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            // Topic only: no key or payload, and no claim the event was lost, since a delivery timeout
            // can expire after the broker wrote the record.
            assertThat(event.getFormattedMessage()).isEqualTo("[Kafka] Publish to topic [welcome-message-dlt] failed");
            assertThat(event.getThrowableProxy()).isNotNull();
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo(cause.getMessage());
        });
    }
}
