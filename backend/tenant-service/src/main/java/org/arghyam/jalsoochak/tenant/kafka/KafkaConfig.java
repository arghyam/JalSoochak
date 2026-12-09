package org.arghyam.jalsoochak.tenant.kafka;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${spring.kafka.consumer.group-id}")
    private String groupId;

    // ── Producer ──────────────────────────────────────────────

    /**
     * How long a send may block its caller waiting for topic metadata or buffer space; Kafka's default is
     * 60 s. The scheduled notification jobs publish one event per recipient on the single scheduler
     * thread, so with the default a broker outage held that thread for a minute per event.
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

    @Bean
    public ConsumerFactory<String, String> consumerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory());
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL);
        return factory;
    }
}
