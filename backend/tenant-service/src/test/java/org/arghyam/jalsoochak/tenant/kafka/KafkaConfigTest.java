package org.arghyam.jalsoochak.tenant.kafka;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.mock.MockProducerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link KafkaConfig}'s producer: how long a publish may hold its caller, and what a failed
 * publish leaves behind in the logs and metrics.
 */
class KafkaConfigTest {

    /** A NUDGE event as tenant-service serializes it: the operator's phone comes second. */
    private static final String NUDGE_JSON =
            "{\"eventType\":\"NUDGE\",\"recipientPhone\":\"919876543210\",\"operatorName\":\"Operator\"}";

    private final Logger rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final MockProducer<String, String> producer =
            new MockProducer<>(false, new StringSerializer(), new StringSerializer());

    @BeforeEach
    void attachAppender() {
        appender.start();
        rootLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        rootLogger.detachAppender(appender);
    }

    /**
     * Kafka's defaults let a send block for 60 s on an unreachable broker and wait 120 s for delivery. The
     * scheduled notification jobs publish one event per recipient on the single scheduler thread, so a
     * broker outage held that thread, and every other tenant's run, for a minute per event.
     */
    @Test
    void producerFactory_boundsHowLongASendBlocksAndWaitsForDelivery() {
        KafkaConfig config = new KafkaConfig();
        ReflectionTestUtils.setField(config, "bootstrapServers", "broker:9092");

        assertThat(config.producerFactory().getConfigurationProperties())
                .containsEntry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "broker:9092")
                .containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5_000)
                .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000);
    }

    @Test
    void kafkaTemplate_countsAFailedPublishUnderItsTopic() {
        failOnePublish();

        Timer failures = meterRegistry.find("spring.kafka.template")
                .tags("topic", "common-topic", "result", "failure")
                .timer();
        assertThat(failures).isNotNull();
        assertThat(failures.count()).isEqualTo(1);
    }

    /**
     * Prometheus keeps one set of tag keys per meter name and drops a meter registered with another. The
     * template registers its success timer before any record exists, so without a {@code topic} tag on
     * that timer every per-topic timer, and with it the failure count, is missing from the scrape.
     */
    @Test
    void kafkaTemplate_exportsAFailedPublishToPrometheusUnderItsTopic() {
        PrometheusMeterRegistry prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

        failOnePublish(prometheus);

        assertThat(prometheus.scrape()).containsPattern(
                "spring_kafka_template_seconds_count\\{[^}]*result=\"failure\"[^}]*topic=\"common-topic\"[^}]*} 1\\.0");
    }

    /**
     * Spring Kafka's default producer listener logs the start of the payload at ERROR, and a NUDGE
     * payload starts with the operator's phone number, which may be logged only at DEBUG.
     */
    @Test
    void kafkaTemplate_logsAFailedPublishAtError_withoutThePayload() {
        failOnePublish();

        assertThat(appender.list)
                .filteredOn(event -> event.getLevel() == Level.ERROR)
                .extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("common-topic"));
        assertThat(appender.list)
                .filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
                .extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(message -> message.contains("919876543210"));
    }

    private void failOnePublish() {
        failOnePublish(meterRegistry);
    }

    private void failOnePublish(MeterRegistry registry) {
        KafkaTemplate<String, String> template =
                new KafkaConfig().kafkaTemplate(new MockProducerFactory<>(() -> producer));
        // The template builds its timer from the context's MeterRegistry once every singleton exists.
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean(MeterRegistry.class, () -> registry);
        context.refresh();
        template.setApplicationContext(context);
        template.afterSingletonsInstantiated();

        template.send("common-topic", "1:77", NUDGE_JSON);
        producer.errorNext(new TimeoutException("Topic common-topic not present in metadata after 5000 ms."));
    }
}
