package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.AccountResponse;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

//Consume verification.required
//Generate OTP and ask user to verify


@Service
@Slf4j
@RequiredArgsConstructor
public class TransactionEventConsumer {
    private final TransactionService transactionService;
    private final TransactionRepository transactionRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final AccountServiceClient accountServiceClient;
    private static final long OTP_EXPIRY_MINUTES = 5;
    // Math.random() is predictable; an OTP must come from a cryptographically secure generator
    private static final SecureRandom OTP_RANDOM = new SecureRandom();
    private static final long OTP_SEND_TIMEOUT_SECONDS = 10;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private static final String TRANSACTION_OTP_TOPIC = "transaction.otp.generated";

    // None of these listeners swallow exceptions: a failure propagates to KafkaConsumerConfig's error handler,
    // which retries and then parks the record on "<topic>.DLT". That is only safe because every handler is
    // idempotent - status guards plus idempotent credits mean a retry finishes the work without repeating it.

    @KafkaListener(topics = "verification.required")
    public void consumeVerificationRequired(@Payload Map<String, Object> payload) {
        String transactionId = requireField(payload, "transactionId");
        String accountNumber = requireField(payload, "senderAccountNumber");
        String reason = (String) payload.get("reason");
        log.info("Verification required - transaction: {} reason: {} ", transactionId, reason);

        Transaction transaction = transactionRepository.findById(transactionId).orElseThrow(() -> new IllegalArgumentException("Transaction not found"));

        if (transaction.getStatus() == TransactionStatus.PROCESSING) {
            //Claim the transition first so a concurrent redelivery loses the optimistic-lock race
            //before it can overwrite the OTP or re-publish the notification
            transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
            try {
                transactionRepository.save(transaction);
            } catch (ObjectOptimisticLockingFailureException e) {
                log.warn("Transaction {} already being verified by a concurrent delivery - skipping", transactionId);
                return;
            }
        } else if (transaction.getStatus() == TransactionStatus.PENDING_VERIFICATION) {
            // A previous attempt claimed the transaction but failed before the OTP was stored or sent.
            // Resume it, otherwise the transfer stays PENDING_VERIFICATION forever with the money deducted.
            log.info("Transaction {} already PENDING_VERIFICATION - resuming OTP delivery", transactionId);
        } else {
            log.warn("Transaction {} is {} - verification no longer applicable, skipping", transactionId, transaction.getStatus());
            return;
        }

        //Store OTP in redis which will be expired in 5 minutes. setIfAbsent keeps an OTP from an earlier
        //attempt, so a redelivery re-sends the same code instead of invalidating one the user may already have.
        String otpKey = "verification:otp:" + transactionId;
        String candidateOtp = String.format("%06d", OTP_RANDOM.nextInt(1_000_000));
        Boolean stored = redisTemplate.opsForValue().setIfAbsent(otpKey, candidateOtp, OTP_EXPIRY_MINUTES, TimeUnit.MINUTES);
        String otp = Boolean.TRUE.equals(stored) ? candidateOtp : redisTemplate.opsForValue().get(otpKey);
        if (otp == null) {
            throw new IllegalStateException("OTP for transaction " + transactionId + " could not be stored or read back");
        }
        log.info("OTP {} for transaction: {} expires in {} min", Boolean.TRUE.equals(stored) ? "generated" : "reused", transactionId, OTP_EXPIRY_MINUTES);

        // The OTP email is required - without it the user cannot verify - so a failed lookup must fail the attempt
        AccountResponse senderAccount = accountServiceClient.getAccount(accountNumber);
        if (senderAccount == null || senderAccount.getEmail() == null) {
            throw new IllegalStateException("No email on file for account " + accountNumber + " - cannot deliver OTP");
        }

        Map<String, Object> otpEvent = new HashMap<>();
        otpEvent.put("transactionId", transactionId);
        otpEvent.put("accountNumber", accountNumber);
        otpEvent.put("reason", reason);
        otpEvent.put("otp", otp);
        otpEvent.put("amount", payload.get("amount"));
        otpEvent.put("email", senderAccount.getEmail());
        // Sent directly rather than via the outbox so OTPs are never stored in the database. Waiting for the broker's
        // ack makes a failed send throw: the error handler retries, and the handler resumes and re-sends the same OTP.
        try {
            kafkaTemplate.send(TRANSACTION_OTP_TOPIC, transactionId, otpEvent).get(OTP_SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending OTP for transaction " + transactionId, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Failed to send OTP for transaction " + transactionId, e);
        }
    }

    @KafkaListener(topics = "fraud.check.clean")
    public void consumeFraudCheckCleanResult(@Payload Map<String, Object> payload) {
        transactionService.processCleanResult(requireField(payload, "transactionId"));
    }

    @KafkaListener(topics = "fraud.check.failed")
    public void consumeFraudCheckFailed(@Payload Map<String, Object> payload) {
        String transactionId = requireField(payload, "transactionId");
        String reason = (String) payload.get("reason");
        log.warn("Fraud check failed - transaction: {} reason: {} - compensating", transactionId, reason);
        transactionService.processFraudCheckFailure(transactionId, reason);
    }

    @KafkaListener(topics = "payment.completed")
    public void consumePaymentCompleted(@Payload Map<String, Object> payload) {
        String paymentId = requireField(payload, "paymentId");
        String userId = requireField(payload, "userId");
        String accountNumber = requireField(payload, "accountNumber");
        String stripePaymentIntentId = (String) payload.get("stripePaymentIntentId");
        BigDecimal amount = new BigDecimal(requireField(payload, "amount"));
        transactionService.processDeposit(paymentId, accountNumber, userId, amount, stripePaymentIntentId);
    }

    // IllegalArgumentException is classified as non-retryable, so a malformed event goes straight to the DLT
    private static String requireField(Map<String, Object> payload, String field) {
        Object value = payload.get(field);
        if (value == null) {
            throw new IllegalArgumentException("Event payload missing required field '" + field + "': " + payload);
        }
        return value.toString();
    }
}
