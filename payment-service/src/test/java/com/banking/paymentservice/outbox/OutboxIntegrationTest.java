package com.banking.paymentservice.outbox;

import com.banking.paymentservice.entity.Payment;
import com.banking.paymentservice.entity.PaymentStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import repository.PaymentRepository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs against the real Postgres database (provided by CI). Also proves OutboxEventRepository is registered:
 * payment-service restricts JPA repository scanning via @EnableJpaRepositories on PaymentService.
 */
@SpringBootTest(properties = {
        "spring.kafka.admin.auto-create=false", // CI has no Kafka broker
        "outbox.initial-delay-ms=3600000"       // keep the scheduled publisher from touching rows mid-test
})
class OutboxIntegrationTest {

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private final String marker = "outbox-it-" + UUID.randomUUID();

    @AfterEach
    void cleanUp() {
        outboxEventRepository.findAll().stream().filter(e -> e.getPayload().contains(marker)).forEach(outboxEventRepository::delete);
        paymentRepository.findAll().stream().filter(p -> marker.equals(p.getUserId())).forEach(paymentRepository::delete);
    }

    private Payment newPayment() {
        Payment payment = new Payment();
        payment.setUserId(marker);
        payment.setAccountNumber("111111111111");
        payment.setAmount(new BigDecimal("25.00"));
        payment.setCurrency("usd");
        payment.setStatus(PaymentStatus.COMPLETED);
        return payment;
    }

    private List<OutboxEvent> markerEvents() {
        return outboxEventRepository.findAll().stream().filter(e -> e.getPayload().contains(marker)).toList();
    }

    @Test
    void statusChangeAndEventCommitTogether() {
        transactionTemplate.executeWithoutResult(status -> {
            paymentRepository.save(newPayment());
            outboxService.enqueue("payment.completed", "pay-x", Map.of("marker", marker));
        });

        assertThat(paymentRepository.findAll()).anyMatch(p -> marker.equals(p.getUserId()));
        assertThat(markerEvents()).singleElement().satisfies(e -> assertThat(e.getMessageKey()).isEqualTo("pay-x"));
    }

    @Test
    void statusChangeAndEventRollBackTogether() {
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            paymentRepository.save(newPayment());
            outboxService.enqueue("payment.completed", "pay-x", Map.of("marker", marker));
            throw new IllegalStateException("failure after both writes");
        })).hasMessage("failure after both writes");

        assertThat(paymentRepository.findAll()).noneMatch(p -> marker.equals(p.getUserId()));
        assertThat(markerEvents()).isEmpty();
    }

    @Test
    void enqueueOutsideATransactionIsRejected() {
        assertThatThrownBy(() -> outboxService.enqueue("payment.completed", "pay-x", Map.of("marker", marker)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void lockUnpublishedBatchQueryRuns() {
        transactionTemplate.executeWithoutResult(status ->
                outboxService.enqueue("payment.completed", "pay-x", Map.of("marker", marker)));

        List<OutboxEvent> batch = transactionTemplate.execute(status ->
                outboxEventRepository.lockUnpublishedBatch(1000).stream().filter(e -> e.getPayload().contains(marker)).toList());

        assertThat(batch).hasSize(1);
    }
}
