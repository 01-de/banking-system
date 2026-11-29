package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.AccountResponse;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.entity.TransactionType;
import com.banking.transactionservice.event.TransactionCompletedEvent;
import com.banking.transactionservice.event.TransactionInitiatedEvent;
import com.banking.transactionservice.outbox.OutboxService;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.AllArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@Slf4j
@AllArgsConstructor
@EnableFeignClients(basePackages = "com.banking.transactionservice.client")
public class TransactionService {
    private final TransactionRepository transactionRepository;
    private final AccountServiceClient accountServiceClient;
    // Events are written to the outbox in the same DB transaction as the state change they describe, and relayed
    // to Kafka by OutboxPublisher - so a state change can never commit while its event is lost.
    private final OutboxService outboxService;
    private final TransactionTemplate transactionTemplate;
    private final RedisTemplate<String, String> redisTemplate;



    private static final String TRANSACTION_INITIATED_TOPIC = "transaction.initiated";
    private static final String TRANSACTION_COMPLETED_TOPIC = "transaction.completed";
    private static final String TRANSACTION_REFUNDED_TOPIC = "transaction.refunded";
    private static final String TRANSACTION_FRAUD_DETECTED_TOPIC = "fraud.detected";

    public TransactionResponse transfer(@RequestBody TransferRequest request, String userId) {
        // Feign calls to account-service carry a SERVICE token, so account-service cannot tell
        // which user is behind the deduction - the ownership check must happen here, before any money moves.
        requireSenderAccountOwner(request.getSenderAccountNumber(), userId);

        if (request.getIdempotencyKey() != null) {
            Optional<Transaction> existing = transactionRepository.findByIdempotencyKey(request.getIdempotencyKey());
            if (existing.isPresent()) {
                if (!userId.equals(existing.get().getUserId())) {
                    throw new AccessDeniedException("Idempotency key belongs to another user's transaction");
                }
                log.info("Idempotency key {} already used for transaction: {} - returning existing", request.getIdempotencyKey(), existing.get().getId());
                return mapToResponse(existing.get());
            }
        }

        requireValidReceiver(request.getSenderAccountNumber(), request.getReceiverAccountNumber());

        log.info("SAGA START - Transfer: {} -> {} amount: {}", request.getSenderAccountNumber(), request.getReceiverAccountNumber(), request.getAmount());
        accountServiceClient.deductBalance(request.getSenderAccountNumber(), request.getAmount());
        Transaction transaction = new Transaction();
        transaction.setUserId(userId);
        transaction.setSenderAccountNumber(request.getSenderAccountNumber());
        transaction.setReceiverAccountNumber(request.getReceiverAccountNumber());
        transaction.setAmount(request.getAmount());
        transaction.setStatus(TransactionStatus.PROCESSING);
        transaction.setType(TransactionType.TRANSFER);
        transaction.setDescription(request.getDescription());
        transaction.setReferenceNumber(UUID.randomUUID().toString());
        transaction.setIdempotencyKey(request.getIdempotencyKey());
        Transaction saved = transactionTemplate.execute(status -> {
            Transaction persisted = transactionRepository.save(transaction);
            TransactionInitiatedEvent event = new TransactionInitiatedEvent();
            event.setTransactionId(persisted.getId());
            event.setSenderAccountNumber(persisted.getSenderAccountNumber());
            event.setReceiverAccountNumber(persisted.getReceiverAccountNumber());
            event.setAmount(persisted.getAmount());
            event.setDescription(persisted.getDescription());
            outboxService.enqueue(TRANSACTION_INITIATED_TOPIC, null, event);
            return persisted;
        });
        log.info("SAGA STEP 2 - Transaction saved as PROCESSING and TransactionInitiatedEvent queued: {}", saved.getId());
        return mapToResponse(saved);
    }

    public TransactionResponse getTransactionById(@PathVariable String transactionId, Authentication authentication) {
        Transaction transaction = transactionRepository.findById(transactionId).orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
        requireOwnerOrAdmin(transaction, authentication);
        return mapToResponse(transaction);
    }

    public List<TransactionResponse> getTransactionHistory(@PathVariable String accountNumber, Authentication authentication) {
        if (!isAdmin(authentication)) {
            String ownerId = accountServiceClient.getAccount(accountNumber).getUserId();
            if (!ownerId.equals(authentication.getName())) {
                throw new AccessDeniedException("You do not have access to account: " + accountNumber);
            }
        }
        List<Transaction> transactions = transactionRepository.findBySenderAccountNumberOrReceiverAccountNumberOrderByCreatedAtDesc(accountNumber, accountNumber);
        return transactions.stream().map(this::mapToResponse).collect(Collectors.toList());
    }

    public TransactionResponse verifyOTP(String transactionID, String otp, Authentication authentication) {
        log.info("OTP verification for the transaction: {} otp: {}", transactionID, otp);
        Transaction transaction = transactionRepository.findById(transactionID).orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
        requireOwnerOrAdmin(transaction, authentication);

        if (transaction.getStatus() != TransactionStatus.PENDING_VERIFICATION) {
            log.warn("Transaction {} not PENDING_VERIFICATION - already resolved, skipping", transactionID);
            return mapToResponse(transaction);
        }

        String otpKey = "verification:otp:" + transactionID;
        String storedOtp = redisTemplate.opsForValue().get(otpKey);
        if (storedOtp == null) {
            log.warn("OTP expired for the transaction: {}", transactionID);
            String reason = "OTP expired for the transaction: " + transactionID;
            compensateTransaction(transaction, reason);
            return mapToResponse(transaction);
        }
        if (!otp.equals(storedOtp)) {
            log.warn("OTP mismatch for the transaction: {}", transactionID);
            redisTemplate.delete(otpKey);
            String reason = "OTP mismatch for the transaction: " + transactionID;
            blockAccountAndCompensate(transaction, reason);
            return mapToResponse(transaction);
        }

        //OTP correct - complete transaction
        log.info("OTP verified - competing transaction: {}", transactionID);
        redisTemplate.delete(otpKey);
        completeTransaction(transaction);
        return mapToResponse(transaction);
    }

    public void processDeposit(String paymentId, String accountNumber, String userId, java.math.BigDecimal amount, String stripePaymentIntentId) {
        String idempotencyKey = "payment:" + paymentId;
        if (transactionRepository.findByIdempotencyKey(idempotencyKey).isPresent()) {
            log.info("Deposit for payment {} already recorded - ignoring duplicate delivery", paymentId);
            return;
        }

        // Idempotent: if the save below fails and Kafka redelivers, the account is not credited a second time
        accountServiceClient.creditBalance(accountNumber, amount, idempotencyKey);

        Transaction transaction = new Transaction();
        transaction.setUserId(userId);
        transaction.setSenderAccountNumber("EXTERNAL");
        transaction.setReceiverAccountNumber(accountNumber);
        transaction.setAmount(amount);
        transaction.setStatus(TransactionStatus.COMPLETED);
        transaction.setType(TransactionType.DEPOSIT);
        transaction.setDescription("Stripe top-up");
        transaction.setReferenceNumber(stripePaymentIntentId);
        transaction.setIdempotencyKey(idempotencyKey);
        transaction.setCompletedAt(LocalDateTime.now());
        transactionRepository.save(transaction);
        log.info("Recorded deposit transaction for payment: {} account: {}", paymentId, accountNumber);
    }

    public void processCleanResult(String transactionId) {
        Transaction transaction = transactionRepository.findById(transactionId).orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
        if (transaction.getStatus() != TransactionStatus.PROCESSING) {
            log.warn("Transaction {} not PROCESSING - skipping", transactionId);
            return;
        }
        completeTransaction(transaction);
    }

    public void processFraudCheckFailure(String transactionId, String reason) {
        Transaction transaction = transactionRepository.findById(transactionId).orElseThrow(() -> new IllegalArgumentException("Transaction not found"));
        if (transaction.getStatus() != TransactionStatus.PROCESSING) {
            log.warn("Transaction {} not PROCESSING - skipping fraud check failure compensation", transactionId);
            return;
        }
        compensateTransaction(transaction, "Fraud check failed: " + reason);
    }

    public void handleOtpExpired(String transactionId) {
        transactionRepository.findById(transactionId).ifPresent(transaction -> {
            if (transaction.getStatus() != TransactionStatus.PENDING_VERIFICATION) {
                log.info("Transaction {} not PENDING_VERIFICATION - skipping expiry compensation", transactionId);
                return;
            }
            try {
                compensateTransaction(transaction, "OTP verification expired - no action taken");
            } catch (ObjectOptimisticLockingFailureException e) {
                log.warn("Transaction {} already resolved concurrently - skipping expiry compensation", transactionId);
            }
        });
    }

    // The receiver is only credited later, asynchronously, by account-service consuming transaction.completed.
    // Validate it up front so money is never deducted for a transfer that can't be delivered.
    private void requireValidReceiver(String senderAccountNumber, String receiverAccountNumber) {
        if (senderAccountNumber.equals(receiverAccountNumber)) {
            throw new IllegalArgumentException("Sender and receiver accounts must be different");
        }
        // account-service errors (e.g. unknown account) propagate as FeignException before any deduction
        if (accountServiceClient.getAccount(receiverAccountNumber) == null) {
            throw new IllegalArgumentException("Receiver account not found: " + receiverAccountNumber);
        }
    }

    private void requireSenderAccountOwner(String senderAccountNumber, String userId) {
        AccountResponse sender = accountServiceClient.getAccount(senderAccountNumber);
        if (sender == null || !userId.equals(sender.getUserId())) {
            log.warn("Transfer rejected - user {} does not own sender account {}", userId, senderAccountNumber);
            throw new AccessDeniedException("You do not have access to account: " + senderAccountNumber);
        }
    }

    private void requireOwnerOrAdmin(Transaction transaction, Authentication authentication) {
        if (isAdmin(authentication)) {
            return;
        }
        if (!transaction.getUserId().equals(authentication.getName())) {
            throw new AccessDeniedException("You do not have access to transaction: " + transaction.getId());
        }
    }

    private boolean isAdmin(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch("ROLE_ADMIN"::equals);
    }

    private void compensateTransaction(Transaction transaction, String reason) {
        log.warn("SAGA COMPENSATION refunding: {} amount: {}", transaction.getSenderAccountNumber(), transaction.getAmount());
        // Credit money back to sender synchronously
        // Idempotent per transaction: a retry after a later failure must not refund twice
        accountServiceClient.creditBalance(transaction.getSenderAccountNumber(), transaction.getAmount(), "refund:" + transaction.getId());

        // Refund notification for notification-service
        Map<String, Object> refundEvent = new HashMap<>();
        refundEvent.put("transactionId", transaction.getId());
        refundEvent.put("senderAccountNumber", transaction.getSenderAccountNumber());
        refundEvent.put("amount", transaction.getAmount());
        refundEvent.put("reason", reason);
        refundEvent.put("email", lookupEmailForNotification(transaction.getSenderAccountNumber()));

        transaction.setStatus(TransactionStatus.FLAGGED);
        transaction.setDescription(reason + " - SAGA COMPENSATION executed, amount refunded at " + LocalDateTime.now());
        transactionTemplate.executeWithoutResult(status -> {
            transactionRepository.save(transaction);
            outboxService.enqueue(TRANSACTION_REFUNDED_TOPIC, null, refundEvent);
        });
        log.info("SAGA COMPENSATION COMPLETE: {} refunded to {}", transaction.getAmount(), transaction.getSenderAccountNumber());
    }

    private void blockAccountAndCompensate(Transaction transaction, String reason) {
        log.warn("SAGA BLOCKING transaction: {} amount: {}", transaction.getSenderAccountNumber(), transaction.getAmount());
        Map<String, Object> fraudEvent = new HashMap<>();
        fraudEvent.put("transactionId", transaction.getId());
        fraudEvent.put("accountNumber", transaction.getSenderAccountNumber());
        fraudEvent.put("amount", transaction.getAmount());
        fraudEvent.put("reason", reason);
        fraudEvent.put("email", lookupEmailForNotification(transaction.getSenderAccountNumber()));
        // Committed on its own, before the refund: the block must happen even if the refund below fails
        transactionTemplate.executeWithoutResult(status ->
                outboxService.enqueue(TRANSACTION_FRAUD_DETECTED_TOPIC, transaction.getSenderAccountNumber(), fraudEvent));
        log.warn("fraud.detected queued - account: {} will be blocked", transaction.getSenderAccountNumber());

        // SAGA COMPENSATION refund amount to sender
        compensateTransaction(transaction, reason);
    }

    private void completeTransaction(Transaction transaction) {
        // Resolve emails before changing state. Once COMPLETED is saved, a redelivery skips this transaction, so
        // anything that can fail must happen first - otherwise transaction.completed is never published and the
        // receiver is never credited. The lookups are also non-fatal: a missing email only loses the notification.
        String senderEmail = lookupEmailForNotification(transaction.getSenderAccountNumber());
        String receiverEmail = lookupEmailForNotification(transaction.getReceiverAccountNumber());

        transaction.setStatus(TransactionStatus.COMPLETED);
        transaction.setCompletedAt(LocalDateTime.now());
        TransactionCompletedEvent completedEvent = new TransactionCompletedEvent(transaction.getId(), transaction.getSenderAccountNumber(), transaction.getReceiverAccountNumber(), transaction.getAmount(), transaction.getDescription(), senderEmail, receiverEmail);
        // COMPLETED and the event that credits the receiver commit together - neither can exist without the other
        transactionTemplate.executeWithoutResult(status -> {
            transactionRepository.save(transaction);
            outboxService.enqueue(TRANSACTION_COMPLETED_TOPIC, null, completedEvent);
        });

        log.info("SAGA COMPLETED transaction: {}", transaction.getId());
    }

    // Email is only needed for notifications; notification-service skips events without one. Never let a failed
    // lookup block money movement or leave a saga step half-done.
    private String lookupEmailForNotification(String accountNumber) {
        try {
            AccountResponse account = accountServiceClient.getAccount(accountNumber);
            return account != null ? account.getEmail() : null;
        } catch (Exception e) {
            log.warn("Could not look up email for account {} - notification will be skipped: {}", accountNumber, e.getMessage());
            return null;
        }
    }

    private TransactionResponse mapToResponse(Transaction transaction) {
        TransactionResponse response = new TransactionResponse();
        response.setId(transaction.getId());
        response.setDescription(transaction.getDescription());
        response.setAmount(transaction.getAmount());
        response.setStatus(transaction.getStatus());
        response.setReferenceNumber(transaction.getReferenceNumber());
        response.setSenderAccountNumber(transaction.getSenderAccountNumber());
        response.setReceiverAccountNumber(transaction.getReceiverAccountNumber());
        response.setFailureReason(transaction.getFailureReason());
        response.setType(transaction.getType());
        response.setCreatedAt(transaction.getCreatedAt());
        response.setCompletedAt(transaction.getCompletedAt());
        return response;
    }
}
