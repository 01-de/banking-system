package com.banking.transactionservice.outbox;

import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.entity.TransactionType;
import com.banking.transactionservice.repository.TransactionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs against the real Postgres database (provided by CI): verifies the outbox guarantee itself - the state change
 * and its event commit or roll back together - and that the native SKIP LOCKED query is valid SQL.
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false", // CI has no Kafka broker
        "outbox.initial-delay-ms=3600000"       // keep the scheduled publisher from touching rows mid-test
})
class OutboxIntegrationTest {

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private final String marker = "outbox-it-" + UUID.randomUUID();

    @AfterEach
    void cleanUp() {
        outboxEventRepository.findAll().stream()
                .filter(e -> e.getPayload().contains(marker))
                .forEach(outboxEventRepository::delete);
        transactionRepository.findAll().stream()
                .filter(t -> marker.equals(t.getUserId()))
                .forEach(transactionRepository::delete);
    }

    private Transaction newTransaction() {
        Transaction transaction = new Transaction();
        transaction.setUserId(marker);
        transaction.setSenderAccountNumber("111111111111");
        transaction.setReceiverAccountNumber("222222222222");
        transaction.setAmount(new BigDecimal("10.00"));
        transaction.setType(TransactionType.TRANSFER);
        transaction.setStatus(TransactionStatus.PROCESSING);
        return transaction;
    }

    private List<OutboxEvent> markerEvents() {
        return outboxEventRepository.findAll().stream().filter(e -> e.getPayload().contains(marker)).toList();
    }

    @Test
    void stateChangeAndEventCommitTogether() {
        transactionTemplate.executeWithoutResult(status -> {
            transactionRepository.save(newTransaction());
            outboxService.enqueue("transaction.initiated", null, Map.of("marker", marker));
        });

        assertThat(transactionRepository.findAll()).anyMatch(t -> marker.equals(t.getUserId()));
        assertThat(markerEvents()).hasSize(1);
    }

    @Test
    void stateChangeAndEventRollBackTogether() {
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            transactionRepository.save(newTransaction());
            outboxService.enqueue("transaction.initiated", null, Map.of("marker", marker));
            throw new IllegalStateException("failure after both writes");
        })).hasMessage("failure after both writes");

        assertThat(transactionRepository.findAll()).noneMatch(t -> marker.equals(t.getUserId()));
        assertThat(markerEvents()).isEmpty();
    }

    @Test
    void enqueueOutsideATransactionIsRejected() {
        assertThatThrownBy(() -> outboxService.enqueue("transaction.initiated", null, Map.of("marker", marker)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(markerEvents()).isEmpty();
    }

    @Test
    void lockUnpublishedBatchReturnsOnlyUnpublishedInInsertionOrder() {
        transactionTemplate.executeWithoutResult(status -> {
            outboxService.enqueue("t", null, Map.of("marker", marker, "n", 1));
            outboxService.enqueue("t", null, Map.of("marker", marker, "n", 2));
            outboxService.enqueue("t", null, Map.of("marker", marker, "n", 3));
        });
        transactionTemplate.executeWithoutResult(status -> markerEvents().stream()
                .filter(e -> e.getPayload().contains("\"n\":2"))
                .forEach(e -> {
                    e.setPublishedAt(java.time.LocalDateTime.now());
                    outboxEventRepository.save(e);
                }));

        List<OutboxEvent> batch = transactionTemplate.execute(status ->
                outboxEventRepository.lockUnpublishedBatch(1000).stream()
                        .filter(e -> e.getPayload().contains(marker)).toList());

        assertThat(batch).extracting(e -> e.getPayload().contains("\"n\":1") ? 1 : 3).containsExactly(1, 3);
    }
}
