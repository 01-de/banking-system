package com.banking.transactionservice.config;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.util.List;

@Slf4j
@Configuration
public class KafkaConsumerConfig {

    // Every topic this service consumes; each gets a "<topic>.DLT" for records that exhaust their retries
    static final List<String> CONSUMED_TOPICS = List.of(
            "verification.required",
            "fraud.check.clean",
            "fraud.check.failed",
            "payment.completed"
    );
    static final String DLT_SUFFIX = ".DLT";
    private static final long RETRY_INTERVAL_MS = 1000L;
    private static final long MAX_RETRIES = 3L;

    // Created on startup by Spring's KafkaAdmin if missing (needs topic-create permission on the broker).
    @Bean
    public KafkaAdmin.NewTopics deadLetterTopics() {
        return new KafkaAdmin.NewTopics(CONSUMED_TOPICS.stream()
                .map(topic -> TopicBuilder.name(topic + DLT_SUFFIX).partitions(1).build())
                .toArray(NewTopic[]::new));
    }

    // Picked up by Spring Boot's default listener container factory. A listener that throws is retried
    // MAX_RETRIES times, 1s apart; if it still fails the record is published to "<topic>.DLT" so it stays
    // visible and replayable instead of being silently committed past.
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaOperations) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaOperations,
                // partition -1: let the producer choose, so the DLT doesn't need as many partitions as the source
                (record, ex) -> {
                    log.error("Sending record from {} (offset {}) to dead-letter topic after retries: {}",
                            record.topic(), record.offset(), ex.getMessage());
                    return new TopicPartition(record.topic() + DLT_SUFFIX, -1);
                });
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, new FixedBackOff(RETRY_INTERVAL_MS, MAX_RETRIES));
        // Malformed payloads and unknown transactions will never succeed on retry - send them straight to the DLT
        handler.addNotRetryableExceptions(IllegalArgumentException.class);
        return handler;
    }
}
