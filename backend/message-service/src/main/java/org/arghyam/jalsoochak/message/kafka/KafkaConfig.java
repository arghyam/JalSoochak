package org.arghyam.jalsoochak.message.kafka;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.message.util.PhoneRedactor;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.HashMap;
import java.util.Map;

@Configuration
@RequiredArgsConstructor
@Slf4j
public class KafkaConfig {

    private final KafkaProperties kafkaProperties;
    private final ObjectProvider<SslBundles> sslBundles;

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    // ── Producer ──────────────────────────────────────────────

    /**
     * How long a send may block its caller waiting for topic metadata or buffer space; Kafka's default is
     * 60 s. Most publishes run on the {@code common-topic} listener thread, one per pod, so with the
     * default a broker outage stalled every notification on the pod for a minute per publish.
     */
    private static final int MAX_BLOCK_MS = 5_000;

    /**
     * How long a record may wait for the broker's acknowledgement, retries included, before its send
     * fails; Kafka's default is 120 s. Must be at least {@code linger.ms + request.timeout.ms} (0 + 30 s).
     */
    private static final int DELIVERY_TIMEOUT_MS = 30_000;

    /** Built from this map alone: Spring Boot's {@code spring.kafka.producer.*} settings do not reach it. */
    @Bean
    public ProducerFactory<String, String> producerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, MAX_BLOCK_MS);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, DELIVERY_TIMEOUT_MS);
        return new DefaultKafkaProducerFactory<>(props);
    }

    /**
     * A failed send is logged by {@link PublishFailureListener}, without the payload, and counted by the
     * template's {@code spring.kafka.template} timer ({@code result=failure}), tagged here with its topic.
     *
     * <p>The template registers its success timer before any record exists, so that timer takes its
     * {@code topic} from the static tag, {@code none}. Prometheus drops a meter whose tag keys differ from
     * the first one registered under its name, so without that tag no per-topic timer reaches the scrape.</p>
     */
    @Bean
    public KafkaTemplate<String, String> kafkaTemplate(ProducerFactory<String, String> producerFactory) {
        KafkaTemplate<String, String> template = new KafkaTemplate<>(producerFactory);
        template.setProducerListener(new PublishFailureListener());
        template.setMicrometerTags(Map.of("topic", "none"));
        template.setMicrometerTagsProvider(producerRecord -> Map.of("topic", producerRecord.topic()));
        return template;
    }

    // ── Consumer ──────────────────────────────────────────────

    /**
     * The {@code common-topic} consumer, built on the {@code spring.kafka.consumer.*} settings.
     *
     * <p>Defining this bean switches off Spring Boot's own consumer factory, and with it the automatic
     * use of those settings, so they are applied here. They bound the poll: every record one poll
     * returns ({@code max-poll-records}) must be handled within {@code max.poll.interval.ms}, or the
     * consumer is evicted and the whole poll is delivered, and its messages sent, again.</p>
     *
     * <p>{@code @Primary} so the tenant-event factory below cannot make a ConsumerFactory injection
     * ambiguous; this one is the service's main consumer.</p>
     */
    @Bean
    @Primary
    public ConsumerFactory<String, String> consumerFactory() {
        Map<String, Object> props = new HashMap<>(
                kafkaProperties.buildConsumerProperties(sslBundles.getIfAvailable()));
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.putIfAbsent(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory(
            KafkaTemplate<String, String> kafkaTemplate) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory());

        ExponentialBackOff backOff = new ExponentialBackOff(10_000L, 2.0);
        backOff.setMaxInterval(60_000L);      // cap at 60s per retry
        // 4 retries — 10s, 20s, 40s, 60s (130s of waiting) — then the recoverer runs. The limit is
        // compared against the elapsed time *before* each interval is handed out, so a 90s budget
        // still permits the 60s attempt that starts at 70s. Retries block this partition, and
        // common-topic carries every event type, so keep the total well under
        // max.poll.interval.ms (600s).
        backOff.setMaxElapsedTime(90_000L);
        // Route exhausted messages to <topic>.DLT rather than silently dropping them
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                neverBlockingRecoverer(new DeadLetterPublishingRecoverer(kafkaTemplate)), backOff);
        // Deserialization failures are permanent — skip retries and go straight to DLT
        errorHandler.addNotRetryableExceptions(DeserializationException.class);
        factory.setCommonErrorHandler(errorHandler);

        return factory;
    }

    // ── Tenant event consumer (provider cache eviction) ───────

    /**
     * Consumer factory for {@code tenant-service-topic}, used only by
     * {@code TenantConfigUpdatedListener}.
     *
     * <p>PER-TENANT-PROVIDERS: separate from {@link #consumerFactory()} for one setting —
     * {@code auto.offset.reset=latest}. That listener joins under a group id generated fresh on
     * every startup so each replica evicts its own cache (O2-10), and a new group id with
     * {@code earliest} would replay the topic's whole retention on the first poll to evict caches
     * that are still empty. The group id itself is set on the listener, not here, because a
     * {@code @KafkaListener}'s {@code groupId} overrides the factory's.
     */
    @Bean
    public ConsumerFactory<String, String> tenantEventConsumerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        return new DefaultKafkaConsumerFactory<>(props);
    }

    /**
     * Listener container for {@code tenant-service-topic}.
     *
     * <p>PER-TENANT-PROVIDERS: deliberately plain — no retry back-off and no dead-letter recoverer,
     * which is the opposite of {@link #kafkaListenerContainerFactory()}. A cache eviction that
     * fails costs one stale entry until the TTL expires, so it is not worth a 90-second retry
     * budget on a shared listener thread, and republishing it to {@code tenant-service-topic.DLT}
     * would create a topic nothing consumes. The listener catches its own exceptions, so the
     * container's default error handling is never reached in practice.
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> tenantEventListenerContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(tenantEventConsumerFactory());
        return factory;
    }

    /**
     * Wraps the dead-letter recoverer so that a failed DLT publish cannot turn bounded retries into an
     * endless loop.
     *
     * <p>When the recoverer throws — most commonly because {@code <topic>.DLT} does not exist on a
     * broker with {@code auto.create.topics.enable=false} — {@link DefaultErrorHandler} logs
     * "Error handler threw an exception" and seeks back to the failed offset. The record is then
     * re-consumed from the top, forever. For a listener whose handlers have external side effects that
     * is not a retry, it is a broadcast: every pass around the loop re-ran the notification handler and
     * sent the officer another WhatsApp message.</p>
     *
     * <p>Swallowing the publish failure lets the offset commit, so the poison record is dropped after
     * its normal retry budget. The record's topic/partition/offset is logged at ERROR so the event can
     * still be replayed from the log if it matters. The payload itself stays at DEBUG and with phone
     * numbers redacted: notification events carry operator and officer mobile numbers, which are PII
     * and must never reach an INFO/WARN/ERROR line. Exception <em>messages</em> are held back for the
     * same reason — a WhatsApp provider or JDBC failure routinely echoes the payload it choked on — so
     * ERROR carries the exception types and DEBUG carries the stack traces.</p>
     */
    static ConsumerRecordRecoverer neverBlockingRecoverer(ConsumerRecordRecoverer delegate) {
        return (consumerRecord, exception) -> {
            try {
                delegate.accept(consumerRecord, exception);
            } catch (Exception dltFailure) {
                log.error("[Kafka] Dead-letter publish failed for {}-{}@{}; dropping the record to avoid an"
                                + " endless redelivery loop (handlers with external side effects would re-run"
                                + " on every pass). Original failure: {}. DLT failure: {}."
                                + " Enable DEBUG on this logger for the payload and stack traces.",
                        consumerRecord.topic(), consumerRecord.partition(), consumerRecord.offset(),
                        exception == null ? "unknown" : exception.getClass().getName(),
                        dltFailure.getClass().getName());
                log.debug("[Kafka] Dropped record {}-{}@{} payload (phone numbers redacted): {}",
                        consumerRecord.topic(), consumerRecord.partition(), consumerRecord.offset(),
                        redactPhoneNumbers(consumerRecord.value()), dltFailure);
            }
        };
    }

    /**
     * Masks anything that looks like a phone number — a run of 10 or more digits, which covers both the
     * bare 10-digit mobile and the {@code 91XXXXXXXXXX} E.164 form used throughout these events —
     * keeping the last four digits so two records can still be told apart.
     *
     * <p>Delegates to {@link PhoneRedactor}, which the WhatsApp delivery-status reader also uses: a
     * provider's failure payload carries the recipient's raw number in its {@code destination} field, so
     * the same masking is needed there. Kept as a method here so this class's existing callers and
     * tests are unaffected.</p>
     */
    static String redactPhoneNumbers(Object payload) {
        return PhoneRedactor.redact(payload);
    }
}
