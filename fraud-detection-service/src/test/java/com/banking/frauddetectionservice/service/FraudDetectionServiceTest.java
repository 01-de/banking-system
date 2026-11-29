package com.banking.frauddetectionservice.service;

import com.banking.frauddetectionservice.client.AccountServiceClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FraudDetectionServiceTest {

    @Mock
    private AccountServiceClient accountServiceClient;

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @SuppressWarnings("unchecked")
    private final HashOperations<String, Object, Object> hashOperations = mock(HashOperations.class);

    @InjectMocks
    private FraudDetectionService fraudDetectionService;

    @BeforeEach
    void setUp() {
        // Sends are now awaited, so the mock must return a completed future
        org.mockito.Mockito.lenient().when(kafkaTemplate.send(org.mockito.ArgumentMatchers.anyString(), any(), any()))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        ReflectionTestUtils.setField(fraudDetectionService, "maxTransactionPerMinute", 5);
        ReflectionTestUtils.setField(fraudDetectionService, "suspiciousAmountMultiplier", 3.0);
        ReflectionTestUtils.setField(fraudDetectionService, "maxBalancePercentage", 0.9);
    }

    private Map<String, Object> payload(String transactionId, String accountNumber, String amount) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("transactionId", transactionId);
        payload.put("senderAccountNumber", accountNumber);
        payload.put("amount", amount);
        return payload;
    }

    private void stubCleanVelocityAndAmount() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        when(hashOperations.get(anyString(), eq("sumCents"))).thenReturn(null);
        when(hashOperations.get(anyString(), eq("count"))).thenReturn(null);
    }

    @Test
    void checkTransaction_publishesCleanEventWhenNothingSuspicious() {
        stubCleanVelocityAndAmount();
        when(accountServiceClient.getAccountBalance("123456789012")).thenReturn(new BigDecimal("1000.00"));

        fraudDetectionService.checkTransaction(payload("txn-1", "123456789012", "50.00"));

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("fraud.check.clean"), eq("txn-1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue()).containsEntry("isFraud", false);
        verify(kafkaTemplate, never()).send(eq("verification.required"), any(), any());
    }

    @Test
    void checkTransaction_requestsVerificationWhenVelocityLimitExceeded() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(6L);
        when(accountServiceClient.getAccountBalance("123456789012")).thenReturn(new BigDecimal("1000.00"));

        fraudDetectionService.checkTransaction(payload("txn-1", "123456789012", "50.00"));

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("verification.required"), eq("txn-1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue().get("reason").toString()).contains("Velocity limit");
        verify(kafkaTemplate, never()).send(eq("fraud.check.clean"), any(), any());
    }

    @Test
    void checkTransaction_requestsVerificationWhenAmountExceedsHistoricalAverage() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);
        when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        // average = 1000 cents / 1 = $10.00; threshold = $30.00 (3x)
        when(hashOperations.get(anyString(), eq("sumCents"))).thenReturn("1000");
        when(hashOperations.get(anyString(), eq("count"))).thenReturn("1");
        when(accountServiceClient.getAccountBalance("123456789012")).thenReturn(new BigDecimal("100000.00"));

        fraudDetectionService.checkTransaction(payload("txn-1", "123456789012", "50.00"));

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("verification.required"), eq("txn-1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue().get("reason").toString()).contains("exceeds 3x your average");
    }

    @Test
    void checkTransaction_requestsVerificationWhenAmountExceedsBalanceThreshold() {
        stubCleanVelocityAndAmount();
        when(accountServiceClient.getAccountBalance("123456789012")).thenReturn(new BigDecimal("100.00"));

        // 95.00 > 90% of 100.00
        fraudDetectionService.checkTransaction(payload("txn-1", "123456789012", "95.00"));

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("verification.required"), eq("txn-1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue().get("reason").toString()).contains("90%");
    }

    @Test
    void checkTransaction_skipsBalanceCheckWhenBalanceIsZeroOrNegative() {
        stubCleanVelocityAndAmount();
        when(accountServiceClient.getAccountBalance("123456789012")).thenReturn(BigDecimal.ZERO);

        fraudDetectionService.checkTransaction(payload("txn-1", "123456789012", "999999.00"));

        verify(kafkaTemplate).send(eq("fraud.check.clean"), eq("txn-1"), any());
    }

    @Test
    void publishFraudCheckFailed_sendsFailureEventWithReason() {
        Map<String, Object> payload = payload("txn-1", "123456789012", "50.00");

        fraudDetectionService.publishFraudCheckFailed(payload, "Account service unavailable");

        ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("fraud.check.failed"), eq("txn-1"), eventCaptor.capture());
        assertThat(eventCaptor.getValue()).containsEntry("reason", "Account service unavailable");
        assertThat(eventCaptor.getValue()).containsEntry("senderAccountNumber", "123456789012");
    }

    @Test
    void publishFraudCheckFailed_throwsWhenBrokerDoesNotAcknowledgeSoKafkaRedelivers() {
        when(kafkaTemplate.send(eq("fraud.check.failed"), eq("txn-1"), any()))
                .thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new RuntimeException("broker unreachable")));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> fraudDetectionService.publishFraudCheckFailed(
                        Map.of("transactionId", "txn-1", "senderAccountNumber", "111111111111"), "boom"))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("broker unreachable");
    }
}
