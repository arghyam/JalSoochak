package org.arghyam.jalsoochak.message.kafka;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.mock.MockProducerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * Unit tests for {@link KafkaConfig}'s producer and consumer settings and
 * {@link KafkaConfig#neverBlockingRecoverer}.
 *
 * <p>A recoverer that throws makes {@code DefaultErrorHandler} seek back to the failed offset, which
 * re-runs the listener forever. For handlers that send WhatsApp messages that loop is not a retry, it
 * is a broadcast — the incident behind this test had an officer receiving the same daily report over
 * and over while the dead-letter publish kept failing.</p>
 */
@ExtendWith(MockitoExtension.class)
class KafkaConfigTest {

    @Mock
    private ConsumerRecordRecoverer delegate;

    private static ConsumerRecord<String, String> record() {
        return new ConsumerRecord<>("common-topic", 0, 2831582L, "key", "{\"eventType\":\"DAILY_REPORT_KPIS\"}");
    }

    @Test
    void neverBlockingRecoverer_passesTheRecordAndExceptionThroughUnchanged() {
        ConsumerRecordRecoverer wrapped = KafkaConfig.neverBlockingRecoverer(delegate);
        ConsumerRecord<String, String> rec = record();
        IllegalStateException cause = new IllegalStateException("delivery failed");

        wrapped.accept(rec, cause);

        // Neither ConsumerRecord nor Exception overrides equals, so matching on the instances is an
        // identity check: the wrapper must hand the delegate exactly what it was given, not a rebuilt
        // record or a re-wrapped cause, or the dead-letter headers derived from them would change.
        verify(delegate).accept(rec, cause);
        verifyNoMoreInteractions(delegate);
    }

    @Test
    void neverBlockingRecoverer_swallowsADeadLetterPublishFailure() {
        doThrow(new IllegalStateException("Topic common-topic.DLT not present in metadata"))
                .when(delegate).accept(any(), any());
        ConsumerRecordRecoverer wrapped = KafkaConfig.neverBlockingRecoverer(delegate);

        // Must not propagate: a thrown recoverer is what turns the retry budget into an endless loop.
        assertThatCode(() -> wrapped.accept(record(), new IllegalStateException("delivery failed")))
                .doesNotThrowAnyException();
    }

    @Test
    void neverBlockingRecoverer_toleratesANullOriginalException() {
        doThrow(new IllegalStateException("DLT unavailable"))
                .when(delegate).accept(any(), any());
        ConsumerRecordRecoverer wrapped = KafkaConfig.neverBlockingRecoverer(delegate);

        assertThatCode(() -> wrapped.accept(record(), null)).doesNotThrowAnyException();
    }

    // ───────────────────────── payload redaction ─────────────────────────

    /**
     * The dropped-record payload is only ever logged at DEBUG, and phone numbers must be masked even
     * there: notification events carry operator and officer mobile numbers, which are PII.
     */
    @Test
    void redactPhoneNumbers_masksAllButTheLastFourDigits() {
        String redacted = KafkaConfig.redactPhoneNumbers(
                "{\"eventType\":\"NUDGE\",\"phone\":\"919876500025\",\"mobile\":\"9876500026\"}");

        assertThat(redacted)
                .doesNotContain("919876500025")
                .doesNotContain("9876500026")
                .contains("********0025")
                .contains("******0026");
    }

    /** Short numbers — a tenant id, a partition — carry no PII and must stay readable. */
    @Test
    void redactPhoneNumbers_leavesShortNumbersAndNullAlone() {
        assertThat(KafkaConfig.redactPhoneNumbers("{\"tenantId\":1,\"officerUserId\":500}"))
                .isEqualTo("{\"tenantId\":1,\"officerUserId\":500}");
        assertThat(KafkaConfig.redactPhoneNumbers(null)).isNull();
    }

    // ───────────────────────── consumer settings ─────────────────────────

    /**
     * The service's own consumer factory replaces Spring Boot's, so it must apply the
     * {@code spring.kafka.consumer.*} settings itself. Without them the Kafka defaults run (500
     * records per poll, a 300s poll interval), and a poll of pump-operator batches can outlast the
     * interval: the consumer is evicted and the whole poll is delivered, and sent, again.
     */
    @Test
    void consumerFactory_appliesTheConfiguredConsumerSettings() {
        KafkaProperties properties = new KafkaProperties();
        properties.setBootstrapServers(List.of("broker:9092"));
        properties.getConsumer().setGroupId("message-service-group");
        properties.getConsumer().setMaxPollRecords(5);
        properties.getConsumer().getProperties().put("max.poll.interval.ms", "600000");

        assertThat(consumerConfig(properties))
                .containsEntry(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, List.of("broker:9092"))
                .containsEntry(ConsumerConfig.GROUP_ID_CONFIG, "message-service-group")
                .containsEntry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 5)
                .containsEntry(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, "600000")
                .containsEntry(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                .containsEntry(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    }

    /**
     * Every record of one poll must be handled within {@code max.poll.interval.ms}. A pump-operator event
     * carries up to 100 phones, each up to two WhatsApp provider calls at least 500 ms apart, so one event
     * takes 100 s or more. Five per poll took 500 s of the 600 s, and a slower provider pushed the poll
     * over: the consumer was evicted and the poll delivered, and its welcomes sent, again.
     */
    @Test
    void applicationYaml_takesOneEventPerPoll_withinA600sPollInterval() throws IOException {
        PropertySource<?> yaml = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml")).get(0);

        assertThat(String.valueOf(yaml.getProperty("spring.kafka.consumer.max-poll-records")))
                .isEqualTo("1");
        assertThat(String.valueOf(yaml.getProperty("spring.kafka.consumer.properties.max.poll.interval.ms")))
                .isEqualTo("600000");
    }

    @Test
    void consumerFactory_readsFromTheEarliestOffset_unlessConfiguredOtherwise() {
        assertThat(consumerConfig(new KafkaProperties()))
                .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");

        KafkaProperties latest = new KafkaProperties();
        latest.getConsumer().setAutoOffsetReset("latest");
        assertThat(consumerConfig(latest))
                .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
    }

    private static Map<String, Object> consumerConfig(KafkaProperties properties) {
        return config(properties).consumerFactory().getConfigurationProperties();
    }

    private static KafkaConfig config(KafkaProperties properties) {
        return new KafkaConfig(properties, new StaticListableBeanFactory().getBeanProvider(SslBundles.class));
    }

    // ───────────────────────── producer settings ─────────────────────────

    /**
     * Kafka's defaults let a send block for 60 s on an unreachable broker and wait 120 s for delivery.
     * Publishes run on the {@code common-topic} listener thread, so a broker outage stalled every
     * notification on the pod for a minute per publish.
     */
    @Test
    void producerFactory_boundsHowLongASendBlocksAndWaitsForDelivery() {
        KafkaConfig config = config(new KafkaProperties());
        ReflectionTestUtils.setField(config, "bootstrapServers", "broker:9092");

        assertThat(config.producerFactory().getConfigurationProperties())
                .containsEntry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "broker:9092")
                .containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5_000)
                .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000);
    }

    @Test
    void kafkaTemplate_countsAFailedPublishUnderItsTopic() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        failOneDeadLetterPublish(meterRegistry);

        Timer failures = meterRegistry.find("spring.kafka.template")
                .tags("topic", "common-topic.DLT", "result", "failure")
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

        failOneDeadLetterPublish(prometheus);

        assertThat(prometheus.scrape()).containsPattern(
                "spring_kafka_template_seconds_count\\{[^}]*result=\"failure\"[^}]*topic=\"common-topic\\.DLT\"[^}]*} 1\\.0");
    }

    /**
     * Spring Kafka's default producer listener logs the start of the payload at ERROR. A dead-lettered
     * NUDGE carries the operator's phone number near its start, which {@link KafkaConfig#neverBlockingRecoverer}
     * takes care to redact and keep at DEBUG.
     */
    @Test
    void kafkaTemplate_logsAFailedPublishAtError_withoutThePayload() {
        Logger rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        rootLogger.addAppender(appender);
        try {
            failOneDeadLetterPublish(new SimpleMeterRegistry());
        } finally {
            rootLogger.detachAppender(appender);
        }

        assertThat(appender.list)
                .filteredOn(event -> event.getLevel() == Level.ERROR)
                .extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("common-topic.DLT"));
        assertThat(appender.list)
                .filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
                .extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(message -> message.contains("919876543210"));
    }

    private static void failOneDeadLetterPublish(MeterRegistry meterRegistry) {
        MockProducer<String, String> producer =
                new MockProducer<>(false, new StringSerializer(), new StringSerializer());
        KafkaTemplate<String, String> template =
                config(new KafkaProperties()).kafkaTemplate(new MockProducerFactory<>(() -> producer));
        // The template builds its timer from the context's MeterRegistry once every singleton exists.
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean(MeterRegistry.class, () -> meterRegistry);
        context.refresh();
        template.setApplicationContext(context);
        template.afterSingletonsInstantiated();

        template.send("common-topic.DLT", "1:77",
                "{\"eventType\":\"NUDGE\",\"recipientPhone\":\"919876543210\",\"operatorName\":\"Operator\"}");
        producer.errorNext(new TimeoutException("Topic common-topic.DLT not present in metadata after 5000 ms."));
    }
}
