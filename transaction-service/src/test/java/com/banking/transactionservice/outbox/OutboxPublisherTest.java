package com.banking.transactionservice.outbox;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private OutboxKafkaSender sender;

    @Mock
    private TransactionTemplate transactionTemplate;

    private OutboxPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new OutboxPublisher(outboxEventRepository, sender, transactionTemplate);
    }

    private static OutboxEvent event(long id, String topic, String key) {
        OutboxEvent event = new OutboxEvent(topic, key, "{\"id\":" + id + "}");
        event.setId(id);
        return event;
    }

    @Test
    void publishesEveryEventInOrderAndMarksThemPublished() throws Exception {
        OutboxEvent first = event(1, "transaction.initiated", null);
        OutboxEvent second = event(2, "transaction.completed", "txn-1");
        when(outboxEventRepository.lockUnpublishedBatch(OutboxPublisher.BATCH_SIZE)).thenReturn(List.of(first, second));

        publisher.publishBatch();

        InOrder order = inOrder(sender);
        order.verify(sender).sendAndWait("transaction.initiated", null, "{\"id\":1}");
        order.verify(sender).sendAndWait("transaction.completed", "txn-1", "{\"id\":2}");
        assertThat(first.getPublishedAt()).isNotNull();
        assertThat(second.getPublishedAt()).isNotNull();
    }

    @Test
    void stopsAtFirstFailureSoLaterEventsAreNotPublishedAheadOfIt() throws Exception {
        OutboxEvent first = event(1, "transaction.initiated", null);
        OutboxEvent failing = event(2, "transaction.completed", null);
        OutboxEvent third = event(3, "transaction.refunded", null);
        when(outboxEventRepository.lockUnpublishedBatch(OutboxPublisher.BATCH_SIZE)).thenReturn(List.of(first, failing, third));
        // Answer-based so non-matching calls succeed (strict stubs would otherwise reject the other topics)
        org.mockito.Mockito.doAnswer(invocation -> {
            if ("transaction.completed".equals(invocation.getArgument(0))) {
                throw new TimeoutException("broker unreachable");
            }
            return null;
        }).when(sender).sendAndWait(anyString(), any(), anyString());

        publisher.publishBatch();

        assertThat(first.getPublishedAt()).isNotNull();
        assertThat(failing.getPublishedAt()).isNull();
        assertThat(failing.getAttempts()).isEqualTo(1);
        assertThat(failing.getLastError()).contains("broker unreachable");
        verify(sender, never()).sendAndWait(eq("transaction.refunded"), any(), anyString());
        assertThat(third.getPublishedAt()).isNull();
    }

    @Test
    void countsAttemptsAcrossRuns() throws Exception {
        OutboxEvent failing = event(1, "transaction.completed", null);
        failing.setAttempts(OutboxPublisher.WARN_AFTER_ATTEMPTS - 1);
        when(outboxEventRepository.lockUnpublishedBatch(OutboxPublisher.BATCH_SIZE)).thenReturn(List.of(failing));
        doThrow(new TimeoutException("still down")).when(sender).sendAndWait(anyString(), any(), anyString());

        publisher.publishBatch();

        assertThat(failing.getAttempts()).isEqualTo(OutboxPublisher.WARN_AFTER_ATTEMPTS);
        assertThat(failing.getPublishedAt()).isNull();
    }

    @Test
    void doesNothingWhenOutboxEmpty() throws Exception {
        when(outboxEventRepository.lockUnpublishedBatch(OutboxPublisher.BATCH_SIZE)).thenReturn(List.of());

        publisher.publishBatch();

        verify(sender, never()).sendAndWait(anyString(), any(), anyString());
    }

    @Test
    void cleanupDeletesOnlyEventsPublishedBeforeRetentionCutoff() {
        when(transactionTemplate.execute(any())).thenAnswer(invocation ->
                invocation.<org.springframework.transaction.support.TransactionCallback<Integer>>getArgument(0).doInTransaction(null));
        when(outboxEventRepository.deletePublishedBefore(any(LocalDateTime.class))).thenReturn(3);

        publisher.deleteOldPublished();

        org.mockito.ArgumentCaptor<LocalDateTime> cutoff = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
        verify(outboxEventRepository).deletePublishedBefore(cutoff.capture());
        assertThat(cutoff.getValue()).isBefore(LocalDateTime.now().minusDays(OutboxPublisher.RETENTION_DAYS - 1));
        assertThat(cutoff.getValue()).isAfter(LocalDateTime.now().minusDays(OutboxPublisher.RETENTION_DAYS + 1));
    }
}
