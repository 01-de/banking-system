package com.banking.transactionservice.outbox;

import com.banking.transactionservice.event.TransactionCompletedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class OutboxServiceTest {

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @InjectMocks
    private OutboxService outboxService;

    private OutboxEvent enqueueAndCapture(String topic, String key, Object payload) {
        outboxService.enqueue(topic, key, payload);
        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository).save(captor.capture());
        return captor.getValue();
    }

    @SuppressWarnings({"deprecation", "removal"})
    private static String asJsonSerializerWould(Object payload) {
        try (JsonSerializer<Object> serializer = new JsonSerializer<>()) {
            return new String(serializer.serialize("any", payload), StandardCharsets.UTF_8);
        }
    }

    @Test
    void storesPojoPayloadExactlyAsKafkaJsonSerializerWouldHaveSentIt() {
        TransactionCompletedEvent event = new TransactionCompletedEvent("txn-1", "111111111111", "222222222222",
                new BigDecimal("50.00"), "Rent", "a@x.com", null);

        OutboxEvent stored = enqueueAndCapture("transaction.completed", null, event);

        assertThat(stored.getTopic()).isEqualTo("transaction.completed");
        assertThat(stored.getMessageKey()).isNull();
        assertThat(stored.getPayload()).isEqualTo(asJsonSerializerWould(event));
        assertThat(stored.getPayload()).contains("\"amount\":50.00"); // BigDecimal scale preserved, not 50.0
        assertThat(stored.getPublishedAt()).isNull();
        assertThat(stored.getAttempts()).isZero();
    }

    @Test
    void storesMapPayloadAndKey() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("transactionId", "txn-1");
        payload.put("amount", new BigDecimal("100.00"));

        OutboxEvent stored = enqueueAndCapture("fraud.detected", "111111111111", payload);

        assertThat(stored.getMessageKey()).isEqualTo("111111111111");
        assertThat(stored.getPayload()).isEqualTo(asJsonSerializerWould(payload));
    }
}
