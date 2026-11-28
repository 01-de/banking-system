package com.banking.frauddetectionservice.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class FraudDetectionEventConsumerTest {

    @Mock
    private FraudDetectionService fraudDetectionService;

    @InjectMocks
    private FraudDetectionEventConsumer consumer;

    @Test
    void consumeTransactionInitiated_delegatesToFraudDetectionService() {
        Map<String, Object> payload = Map.of("transactionId", "txn-1");

        consumer.consumeTransactionInitiated(payload);

        verify(fraudDetectionService).checkTransaction(payload);
        verify(fraudDetectionService, never()).publishFraudCheckFailed(eq(payload), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void consumeTransactionInitiated_publishesFailureEventWhenCheckThrows() {
        Map<String, Object> payload = Map.of("transactionId", "txn-1");
        doThrow(new RuntimeException("account service down")).when(fraudDetectionService).checkTransaction(payload);

        consumer.consumeTransactionInitiated(payload);

        verify(fraudDetectionService).publishFraudCheckFailed(payload, "account service down");
    }
}
