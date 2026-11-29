package com.banking.transactionservice.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.support.JacksonUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxService {

    // Same mapper Spring Kafka's JsonSerializer uses, so outbox payloads are byte-for-byte what was sent before
    private static final ObjectMapper OBJECT_MAPPER = JacksonUtils.enhancedObjectMapper();

    private final OutboxEventRepository outboxEventRepository;

    /**
     * Records an event to be published to Kafka. MANDATORY: must join the caller's transaction - an outbox
     * write outside one would defeat the point, so fail loudly instead of silently committing on its own.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(String topic, String key, Object payload) {
        String json;
        try {
            json = OBJECT_MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not serialize event for topic " + topic, e);
        }
        outboxEventRepository.save(new OutboxEvent(topic, key, json));
        log.debug("Enqueued outbox event for topic {} key {}", topic, key);
    }
}
