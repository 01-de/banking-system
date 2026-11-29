package com.banking.paymentservice.outbox;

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

    @SuppressWarnings({"deprecation", "removal"})
    private static String asJsonSerializerWould(Object payload) {
        try (JsonSerializer<Object> serializer = new JsonSerializer<>()) {
            return new String(serializer.serialize("any", payload), StandardCharsets.UTF_8);
        }
    }

    @Test
    void storesPayloadExactlyAsKafkaJsonSerializerWouldHaveSentIt() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("paymentId", "pay-1");
        payload.put("amount", new BigDecimal("100.00"));
        payload.put("email", null);

        outboxService.enqueue("payment.completed", "pay-1", payload);

        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository).save(captor.capture());
        OutboxEvent stored = captor.getValue();
        assertThat(stored.getTopic()).isEqualTo("payment.completed");
        assertThat(stored.getMessageKey()).isEqualTo("pay-1");
        assertThat(stored.getPayload()).isEqualTo(asJsonSerializerWould(payload));
        assertThat(stored.getPayload()).contains("\"amount\":100.00");
        assertThat(stored.getPublishedAt()).isNull();
    }
}
