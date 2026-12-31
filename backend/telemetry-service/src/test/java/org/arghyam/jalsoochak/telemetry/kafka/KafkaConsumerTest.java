package org.arghyam.jalsoochak.telemetry.kafka;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class KafkaConsumerTest {

    @Mock
    private TenantConfigRepository tenantConfigRepository;

    private KafkaConsumer consumer;

    private final Logger logger = (Logger) LoggerFactory.getLogger(KafkaConsumer.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level originalLevel;

    @BeforeEach
    void setUp() {
        consumer = new KafkaConsumer(new ObjectMapper(), tenantConfigRepository);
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

    /**
     * common-topic carries login OTPs and phone numbers, and telemetry handles none of its events.
     * The listener that used to be here only logged each raw payload.
     */
    @Test
    void doesNotListenToCommonTopic() {
        boolean listensToCommonTopic = Arrays.stream(KafkaConsumer.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(KafkaListener.class))
                .filter(Objects::nonNull)
                .flatMap(listener -> Arrays.stream(listener.topics()))
                .anyMatch("common-topic"::equals);

        assertThat(listensToCommonTopic).isFalse();
    }

    @Test
    void consumeTenantServiceEventNeverLogsThePayload() {
        consumer.consumeTenantServiceEvent("""
                {"eventType":"TENANT_CONFIG_UPDATED","tenantId":17,"stateCode":"payload-marker-7f3a"}
                """);
        consumer.consumeTenantServiceEvent("""
                {"eventType":"TENANT_CONFIG_UPDATED","stateCode":"payload-marker-7f3a"}
                """);

        assertThat(appender.list)
                .isNotEmpty()
                .extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(message -> message.contains("payload-marker-7f3a"));
    }

    /** Jackson's parse errors quote the text they failed on. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"stateCode\":\"payload-marker-7f3a\",", "payload-marker-7f3a"})
    void malformedEventIsLoggedWithoutItsPayload(String malformed) {
        consumer.consumeTenantServiceEvent(malformed);

        ILoggingEvent warning = onlyWarning();
        assertThat(warning.getFormattedMessage()).contains("not valid JSON").doesNotContain("payload-marker");
        assertThat(warning.getThrowableProxy()).isNull();
    }

    @Test
    void failedInvalidationIsLoggedWithItsCause() {
        doThrow(new IllegalStateException("cache unavailable"))
                .when(tenantConfigRepository).invalidateTenantConfigCache(17);

        consumer.consumeTenantServiceEvent("""
                {"eventType":"TENANT_CONFIG_UPDATED","tenantId":17}
                """);

        assertThat(onlyWarning().getThrowableProxy())
                .isNotNull()
                .extracting(IThrowableProxy::getMessage)
                .isEqualTo("cache unavailable");
    }

    @Test
    void consumeTenantServiceEventInvalidatesTenantConfigCache() {
        consumer.consumeTenantServiceEvent("""
                {"eventType":"TENANT_CONFIG_UPDATED","tenantId":17,"stateCode":"AS","configKeys":["TENANT_SUPPORTED_CHANNELS"]}
                """);

        verify(tenantConfigRepository).invalidateTenantConfigCache(17);
    }

    @Test
    void consumeTenantServiceEventIgnoresOtherEvents() {
        consumer.consumeTenantServiceEvent("""
                {"eventType":"TENANT_UPDATED","tenantId":17}
                """);

        verify(tenantConfigRepository, never()).invalidateTenantConfigCache(17);
    }

    private ILoggingEvent onlyWarning() {
        List<ILoggingEvent> warnings = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .toList();
        assertThat(warnings).hasSize(1);
        return warnings.get(0);
    }
}
