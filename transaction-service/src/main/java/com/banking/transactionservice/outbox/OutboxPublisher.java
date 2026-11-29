package com.banking.transactionservice.outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Relays outbox rows to Kafka. Delivery is at-least-once: a crash after the broker acknowledges a record but
 * before its row is marked published re-sends it on the next run, so consumers must tolerate duplicates.
 */
@Slf4j
@Component
public class OutboxPublisher {

    static final int BATCH_SIZE = 100;
    static final int WARN_AFTER_ATTEMPTS = 10;
    static final int RETENTION_DAYS = 7;

    private final OutboxEventRepository outboxEventRepository;
    private final OutboxKafkaSender sender;
    private final TransactionTemplate transactionTemplate;

    public OutboxPublisher(OutboxEventRepository outboxEventRepository, OutboxKafkaSender sender,
                           TransactionTemplate transactionTemplate) {
        this.outboxEventRepository = outboxEventRepository;
        this.sender = sender;
        this.transactionTemplate = transactionTemplate;
    }

    @Scheduled(fixedDelayString = "${outbox.poll-interval-ms:500}", initialDelayString = "${outbox.initial-delay-ms:5000}")
    public void publishPending() {
        transactionTemplate.executeWithoutResult(status -> publishBatch());
    }

    // Runs inside the transaction that holds the row locks; row changes are flushed when it commits
    void publishBatch() {
        List<OutboxEvent> batch = outboxEventRepository.lockUnpublishedBatch(BATCH_SIZE);
        for (OutboxEvent event : batch) {
            try {
                sender.sendAndWait(event.getTopic(), event.getMessageKey(), event.getPayload());
                event.setPublishedAt(LocalDateTime.now());
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                event.setAttempts(event.getAttempts() + 1);
                event.setLastError(e.toString());
                if (event.getAttempts() >= WARN_AFTER_ATTEMPTS) {
                    log.warn("Outbox event {} for topic {} still unpublished after {} attempts: {}",
                            event.getId(), event.getTopic(), event.getAttempts(), e.toString());
                } else {
                    log.info("Outbox event {} for topic {} not published yet (attempt {}): {}",
                            event.getId(), event.getTopic(), event.getAttempts(), e.toString());
                }
                // Stop here so later events are never published ahead of an earlier one; retry next run
                return;
            }
        }
    }

    @Scheduled(cron = "${outbox.cleanup-cron:0 0 3 * * *}")
    public void deleteOldPublished() {
        Integer deleted = transactionTemplate.execute(status ->
                outboxEventRepository.deletePublishedBefore(LocalDateTime.now().minusDays(RETENTION_DAYS)));
        if (deleted != null && deleted > 0) {
            log.info("Deleted {} published outbox events older than {} days", deleted, RETENTION_DAYS);
        }
    }
}
