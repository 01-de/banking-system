package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.AccountResponse;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransactionEventConsumerTest {

    @Mock
    private TransactionService transactionService;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private AccountServiceClient accountServiceClient;

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @InjectMocks
    private TransactionEventConsumer consumer;

    private Transaction transaction;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(kafkaTemplate.send(anyString(), any(), any()))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        transaction = new Transaction();
        transaction.setId("txn-1");
        transaction.setStatus(TransactionStatus.PROCESSING);
    }

    @Test
    void consumeVerificationRequired_generatesAndCachesOtpThenPublishesEvent() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("verification:otp:txn-1"), anyString(), eq(5L), eq(TimeUnit.MINUTES))).thenReturn(true);
        AccountResponse account = new AccountResponse();
        account.setEmail("john@example.com");
        when(accountServiceClient.getAccount("111111111111")).thenReturn(account);

        consumer.consumeVerificationRequired(Map.of(
                "transactionId", "txn-1",
                "senderAccountNumber", "111111111111",
                "reason", "velocity",
                "amount", "50.00"
        ));

        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.PENDING_VERIFICATION);
        verify(valueOperations).setIfAbsent(eq("verification:otp:txn-1"), anyString(), eq(5L), eq(TimeUnit.MINUTES));

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("transaction.otp.generated"), eq("txn-1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue()).containsEntry("email", "john@example.com");
        assertThat((String) eventCaptor.getValue().get("otp")).matches("\\d{6}");
    }

    @Test
    void consumeVerificationRequired_skipsWhenTransactionNotProcessing() {
        transaction.setStatus(TransactionStatus.COMPLETED);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        consumer.consumeVerificationRequired(Map.of("transactionId", "txn-1", "senderAccountNumber", "111111111111", "reason", "velocity"));

        verify(transactionRepository, never()).save(any());
        verify(kafkaTemplate, never()).send(anyString(), any(), any());
    }

    private static Map<String, Object> verificationPayload() {
        return Map.of("transactionId", "txn-1", "senderAccountNumber", "111111111111", "reason", "velocity", "amount", "50.00");
    }

    private void stubSenderEmail() {
        AccountResponse account = new AccountResponse();
        account.setEmail("john@example.com");
        when(accountServiceClient.getAccount("111111111111")).thenReturn(account);
    }

    @Test
    void consumeVerificationRequired_resumesWhenPendingVerificationButNoOtpStored() {
        // A previous attempt claimed PENDING_VERIFICATION, then failed before storing the OTP
        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("verification:otp:txn-1"), anyString(), eq(5L), eq(TimeUnit.MINUTES))).thenReturn(true);
        stubSenderEmail();

        consumer.consumeVerificationRequired(verificationPayload());

        verify(transactionRepository, never()).save(any());
        verify(kafkaTemplate).send(eq("transaction.otp.generated"), eq("txn-1"), any());
    }

    @Test
    void consumeVerificationRequired_redeliveryResendsExistingOtpInsteadOfReplacingIt() {
        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("verification:otp:txn-1"), anyString(), eq(5L), eq(TimeUnit.MINUTES))).thenReturn(false);
        when(valueOperations.get("verification:otp:txn-1")).thenReturn("654321");
        stubSenderEmail();

        consumer.consumeVerificationRequired(verificationPayload());

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("transaction.otp.generated"), eq("txn-1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue()).containsEntry("otp", "654321");
    }

    @Test
    void consumeVerificationRequired_skipsWhenAlreadyResolved() {
        transaction.setStatus(TransactionStatus.FLAGGED);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        consumer.consumeVerificationRequired(verificationPayload());

        verify(redisTemplate, never()).opsForValue();
        verify(kafkaTemplate, never()).send(anyString(), any(), any());
    }

    @Test
    void consumeVerificationRequired_propagatesSenderEmailLookupFailureForRetry() {
        // The status is already PENDING_VERIFICATION and the OTP stored, so the retry resumes and re-sends it
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("verification:otp:txn-1"), anyString(), eq(5L), eq(TimeUnit.MINUTES))).thenReturn(true);
        when(accountServiceClient.getAccount("111111111111")).thenThrow(new RuntimeException("account-service unavailable"));

        assertThatThrownBy(() -> consumer.consumeVerificationRequired(verificationPayload()))
                .hasMessage("account-service unavailable");

        verify(kafkaTemplate, never()).send(anyString(), any(), any());
    }

    @Test
    void consumeVerificationRequired_rejectsUnknownTransactionAsNonRetryable() {
        when(transactionRepository.findById("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> consumer.consumeVerificationRequired(
                Map.of("transactionId", "missing", "senderAccountNumber", "111111111111", "reason", "velocity")))
                .isInstanceOf(IllegalArgumentException.class);

        verify(kafkaTemplate, never()).send(anyString(), any(), any());
    }

    @Test
    void consumeFraudCheckCleanResult_delegatesToTransactionService() {
        consumer.consumeFraudCheckCleanResult(Map.of("transactionId", "txn-1", "accountNumber", "111111111111"));

        verify(transactionService).processCleanResult("txn-1");
    }

    @Test
    void consumeFraudCheckFailed_delegatesToTransactionService() {
        consumer.consumeFraudCheckFailed(Map.of("transactionId", "txn-1", "reason", "suspicious"));

        verify(transactionService).processFraudCheckFailure("txn-1", "suspicious");
    }

    @Test
    void consumePaymentCompleted_delegatesToTransactionService() {
        consumer.consumePaymentCompleted(Map.of(
                "paymentId", "pay-1",
                "userId", "user-1",
                "accountNumber", "111111111111",
                "stripePaymentIntentId", "pi_123",
                "amount", "50.00"
        ));

        verify(transactionService).processDeposit(eq("pay-1"), eq("111111111111"), eq("user-1"), eq(new java.math.BigDecimal("50.00")), eq("pi_123"));
    }

    @Test
    void consumePaymentCompleted_rejectsPayloadMissingAmountAsNonRetryable() {
        assertThatThrownBy(() -> consumer.consumePaymentCompleted(Map.of(
                "paymentId", "pay-1", "userId", "user-1", "accountNumber", "111111111111")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("amount");

        verify(transactionService, never()).processDeposit(any(), any(), any(), any(), any());
    }

    @Test
    void consumeFraudCheckFailed_propagatesCompensationFailureForRetry() {
        org.mockito.Mockito.doThrow(new RuntimeException("account-service unavailable"))
                .when(transactionService).processFraudCheckFailure("txn-1", "suspicious");

        assertThatThrownBy(() -> consumer.consumeFraudCheckFailed(Map.of("transactionId", "txn-1", "reason", "suspicious")))
                .hasMessage("account-service unavailable");
    }

    @Test
    void consumeVerificationRequired_throwsWhenOtpSendIsNotAcknowledgedSoKafkaRetries() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("verification:otp:txn-1"), anyString(), eq(5L), eq(TimeUnit.MINUTES))).thenReturn(true);
        stubSenderEmail();
        when(kafkaTemplate.send(anyString(), any(), any()))
                .thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new RuntimeException("broker unreachable")));

        assertThatThrownBy(() -> consumer.consumeVerificationRequired(verificationPayload()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to send OTP")
                .hasRootCauseMessage("broker unreachable");
    }
}
