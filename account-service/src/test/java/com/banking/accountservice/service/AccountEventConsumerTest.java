package com.banking.accountservice.service;

import com.banking.accountservice.entity.CreditedTransaction;
import com.banking.accountservice.repository.CreditedTransactionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class AccountEventConsumerTest {

    @Mock
    private AccountService accountService;

    @Mock
    private CreditedTransactionRepository creditedTransactionRepository;

    @InjectMocks
    private AccountEventConsumer consumer;

    @Test
    void consumeTransactionCompleted_creditsReceiverAccount() {
        Map<String, Object> payload = Map.of(
                "transactionId", "txn-1",
                "receiverAccountNumber", "222222222222",
                "amount", "50.00"
        );

        consumer.consumeTransactionCompleted(payload);

        verify(creditedTransactionRepository).saveAndFlush(any(CreditedTransaction.class));
        verify(accountService).creditBalance("222222222222", new BigDecimal("50.00"));
    }

    @Test
    void consumeTransactionCompleted_skipsCreditOnDuplicateDelivery() {
        Map<String, Object> payload = Map.of(
                "transactionId", "txn-1",
                "receiverAccountNumber", "222222222222",
                "amount", "50.00"
        );
        doThrow(new DataIntegrityViolationException("duplicate key"))
                .when(creditedTransactionRepository).saveAndFlush(any(CreditedTransaction.class));

        consumer.consumeTransactionCompleted(payload);

        verify(accountService, never()).creditBalance(any(), any());
    }

    @Test
    void consumeTransactionCompleted_swallowsExceptionOnMalformedPayload() {
        Map<String, Object> malformedPayload = Map.of("transactionId", "txn-1");

        consumer.consumeTransactionCompleted(malformedPayload);

        verify(accountService, never()).creditBalance(any(), any());
    }

    @Test
    void consumeFraudDetected_blocksAccount() {
        Map<String, Object> payload = Map.of("accountNumber", "222222222222");

        consumer.consumeFraudDetected(payload);

        verify(accountService).blockAccount("222222222222");
    }

    @Test
    void consumeFraudDetected_swallowsExceptionWhenBlockingFails() {
        Map<String, Object> payload = Map.of("accountNumber", "222222222222");
        doThrow(new RuntimeException("account not found")).when(accountService).blockAccount("222222222222");

        consumer.consumeFraudDetected(payload);

        verify(accountService).blockAccount("222222222222");
    }
}
