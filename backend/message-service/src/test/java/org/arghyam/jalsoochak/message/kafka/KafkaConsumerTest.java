package org.arghyam.jalsoochak.message.kafka;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.arghyam.jalsoochak.message.service.NotificationEventRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link KafkaConsumer}.
 *
 * <p>Verifies that incoming Kafka messages are forwarded unchanged to
 * {@link NotificationEventRouter#route}, and that exceptions from the
 * router propagate naturally (no swallowing).</p>
 */
@ExtendWith(MockitoExtension.class)
class KafkaConsumerTest {

    @Mock
    private NotificationEventRouter notificationEventRouter;

    @InjectMocks
    private KafkaConsumer consumer;

    private final Logger logger = (Logger) LoggerFactory.getLogger(KafkaConsumer.class);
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
    void consume_neverLogsThePayload_whichCanCarryALoginOtp() {
        String message = "{\"eventType\":\"SEND_LOGIN_OTP\",\"officerPhoneNumber\":\"919876543210\",\"OTP\":\"482913\"}";

        consumer.consume(message);

        assertThat(appender.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(logged -> logged.contains("482913") || logged.contains("919876543210"));
    }

    @Test
    void consume_delegatesMessageToRouter() {
        String message = "{\"eventType\":\"NUDGE\",\"recipientPhone\":\"919876543210\"}";

        consumer.consume(message);

        verify(notificationEventRouter).route(message);
    }

    @Test
    void consume_passesExactPayload_withoutModification() {
        String message = "{\"eventType\":\"ESCALATION\",\"officerPhone\":\"919000000001\"}";

        consumer.consume(message);

        verify(notificationEventRouter).route(message);
        verifyNoMoreInteractions(notificationEventRouter);
    }

    @Test
    void consume_propagatesRouterException_forKafkaRetry() {
        String message = "{\"eventType\":\"NUDGE\"}";
        doThrow(new RuntimeException("Router failed"))
                .when(notificationEventRouter).route(anyString());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> consumer.consume(message))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Router failed");
    }
}
