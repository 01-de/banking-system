package com.banking.accountservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Map;

@Service
@Slf4j
@RequiredArgsConstructor
public class AccountEventConsumer {

    private final AccountService accountService;

    // Consume transaction.completed from kafka
    // No fraud detected and crediting receiver
    //
    // Failures are deliberately NOT swallowed: the exception reaches KafkaConsumerConfig's error handler,
    // which retries and then parks the record on transaction.completed.DLT instead of dropping it.
    // Only a duplicate delivery is handled here - it is expected and harmless.
    @KafkaListener(topics = "transaction.completed")
    public void consumeTransactionCompleted(@Payload Map<String, Object> payload) {
        String transactionId = (String) payload.get("transactionId");
        String receiverAccountNumber = (String) payload.get("receiverAccountNumber");
        Object amountValue = payload.get("amount");
        if (transactionId == null || receiverAccountNumber == null || amountValue == null) {
            throw new IllegalArgumentException("Malformed transaction.completed payload: " + payload);
        }
        BigDecimal amount = new BigDecimal(amountValue.toString());

        try {
            log.info("Crediting account: {} amount: {} for transaction: {}", receiverAccountNumber, amount, transactionId);
            accountService.creditForTransaction(transactionId, receiverAccountNumber, amount);
        } catch (DataIntegrityViolationException e) {
            log.info("Transaction {} already credited - skipping duplicate delivery", transactionId);
        }
    }

    // Consume fraud.detected event from kafka
    // Blocks the flagged account. Not swallowed: if blocking fails the account would stay usable, so the
    // error handler retries and then dead-letters it. Blocking an already-blocked account is harmless.
    @KafkaListener(topics = "fraud.detected")
    public void consumeFraudDetected(@Payload Map<String, Object> payload) {
        Object accountNumber = payload.get("accountNumber");
        if (accountNumber == null) {
            throw new IllegalArgumentException("Malformed fraud.detected payload: " + payload);
        }
        log.info("Fraud detected from account: {}", accountNumber);
        accountService.blockAccount(accountNumber.toString());
    }
}
