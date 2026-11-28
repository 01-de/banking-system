package com.banking.accountservice.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class AccountEventConsumerTest {

    @Mock
    private AccountService accountService;

    @InjectMocks
    private AccountEventConsumer consumer;

    private static Map<String, Object> completedPayload() {
        return Map.of(
                "transactionId", "txn-1",
                "receiverAccountNumber", "222222222222",
                "amount", "50.00"
        );
    }

    @Test
    void consumeTransactionCompleted_creditsReceiverOnceViaTransactionalMethod() {
        consumer.consumeTransactionCompleted(completedPayload());

        verify(accountService).creditForTransaction("txn-1", "222222222222", new BigDecimal("50.00"));
    }

    @Test
    void consumeTransactionCompleted_skipsQuietlyOnDuplicateDelivery() {
        doThrow(new DataIntegrityViolationException("duplicate key"))
                .when(accountService).creditForTransaction("txn-1", "222222222222", new BigDecimal("50.00"));

        assertThatCode(() -> consumer.consumeTransactionCompleted(completedPayload())).doesNotThrowAnyException();
    }

    @Test
    void consumeTransactionCompleted_propagatesCreditFailureSoKafkaRetriesAndDeadLetters() {
        doThrow(new RuntimeException("Account not found for accountNumber: 222222222222"))
                .when(accountService).creditForTransaction("txn-1", "222222222222", new BigDecimal("50.00"));

        assertThatThrownBy(() -> consumer.consumeTransactionCompleted(completedPayload()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Account not found");
    }

    @Test
    void consumeTransactionCompleted_rejectsMalformedPayloadAsNonRetryable() {
        Map<String, Object> malformedPayload = Map.of("transactionId", "txn-1");

        assertThatThrownBy(() -> consumer.consumeTransactionCompleted(malformedPayload))
                .isInstanceOf(IllegalArgumentException.class);

        verify(accountService, never()).creditForTransaction(any(), any(), any());
    }

    @Test
    void consumeFraudDetected_blocksAccount() {
        Map<String, Object> payload = Map.of("accountNumber", "222222222222");

        consumer.consumeFraudDetected(payload);

        verify(accountService).blockAccount("222222222222");
    }

    @Test
    void consumeFraudDetected_propagatesBlockingFailureSoKafkaRetriesAndDeadLetters() {
        Map<String, Object> payload = Map.of("accountNumber", "222222222222");
        doThrow(new RuntimeException("account not found")).when(accountService).blockAccount("222222222222");

        assertThatThrownBy(() -> consumer.consumeFraudDetected(payload))
                .hasMessage("account not found");
    }

    @Test
    void consumeFraudDetected_rejectsMalformedPayloadAsNonRetryable() {
        assertThatThrownBy(() -> consumer.consumeFraudDetected(Map.of("reason", "x")))
                .isInstanceOf(IllegalArgumentException.class);

        verify(accountService, never()).blockAccount(any());
    }
}
