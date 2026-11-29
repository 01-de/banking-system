package com.banking.transactionservice.outbox;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Sends already-serialized outbox JSON as-is. Uses the application's producer settings (brokers, SASL, acks=all,
 * idempotence) but with a String value serializer - the regular JsonSerializer would re-encode the stored JSON
 * as a quoted string.
 *
 * Deliberately not exposed as a KafkaTemplate/ProducerFactory bean: Spring Boot's auto-configured template backs
 * off when one exists, which would break every other KafkaTemplate injection in the service.
 */
@Component
public class OutboxKafkaSender implements DisposableBean {

    static final long SEND_TIMEOUT_SECONDS = 10;

    private final DefaultKafkaProducerFactory<String, String> producerFactory;
    private final KafkaTemplate<String, String> kafkaTemplate;

    public OutboxKafkaSender(KafkaProperties kafkaProperties) {
        Map<String, Object> config = new HashMap<>(kafkaProperties.buildProducerProperties());
        // send() itself blocks fetching metadata while the broker is unreachable (default 60s); cap it so a
        // Kafka outage costs one short attempt per poll instead of stalling the publisher thread
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, (int) TimeUnit.SECONDS.toMillis(SEND_TIMEOUT_SECONDS));
        this.producerFactory = new DefaultKafkaProducerFactory<>(config, new StringSerializer(), new StringSerializer());
        this.kafkaTemplate = new KafkaTemplate<>(producerFactory);
    }

    /** Blocks until the broker acknowledges the record; throws if it doesn't within the timeout. */
    public void sendAndWait(String topic, String key, String payload) throws Exception {
        kafkaTemplate.send(topic, key, payload).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void destroy() {
        producerFactory.destroy();
    }
}
