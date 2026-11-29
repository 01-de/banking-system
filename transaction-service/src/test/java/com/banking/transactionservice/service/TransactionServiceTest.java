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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransactionServiceTest {

    private static final String OWNER_USER_ID = "user-1";

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private AccountServiceClient accountServiceClient;

    @Mock
    private OutboxService outboxService;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private TransactionService transactionService;

    private Transaction transaction;

    private Authentication authenticationAs(String userId, String... roles) {
        Authentication authentication = mock(Authentication.class);
        List<GrantedAuthority> authorities = List.of(roles).stream()
                .map(SimpleGrantedAuthority::new)
                .map(GrantedAuthority.class::cast)
                .toList();
        org.mockito.Mockito.lenient().when(authentication.getName()).thenReturn(userId);
        org.mockito.Mockito.lenient().doReturn(authorities).when(authentication).getAuthorities();
        return authentication;
    }

    private AccountResponse accountResponse(String accountNumber, String userId, String email) {
        AccountResponse response = new AccountResponse();
        response.setAccountNumber(accountNumber);
        response.setUserId(userId);
        response.setEmail(email);
        return response;
    }

    @BeforeEach
    void setUp() {
        // Run transaction callbacks inline; atomicity itself is covered by OutboxIntegrationTest against Postgres
        org.mockito.Mockito.lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation ->
                invocation.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        org.mockito.Mockito.lenient().doAnswer(invocation -> {
            invocation.<java.util.function.Consumer<org.springframework.transaction.TransactionStatus>>getArgument(0).accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());

        transaction = new Transaction();
        transaction.setId("txn-1");
        transaction.setUserId(OWNER_USER_ID);
        transaction.setSenderAccountNumber("111111111111");
        transaction.setReceiverAccountNumber("222222222222");
        transaction.setAmount(new BigDecimal("100.00"));
        transaction.setType(TransactionType.TRANSFER);
        transaction.setStatus(TransactionStatus.PROCESSING);
    }

    // --- transfer ---

    @Test
    void transfer_deductsBalanceSavesProcessingTransactionAndPublishesInitiatedEvent() {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "a@x.com"));
        when(accountServiceClient.getAccount("222222222222")).thenReturn(accountResponse("222222222222", "user-2", "b@x.com"));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));

        TransactionResponse response = transactionService.transfer(request, OWNER_USER_ID);

        verify(accountServiceClient).deductBalance("111111111111", new BigDecimal("50.00"));
        assertThat(response.getStatus()).isEqualTo(TransactionStatus.PROCESSING);
        assertThat(response.getSenderAccountNumber()).isEqualTo("111111111111");

        ArgumentCaptor<TransactionInitiatedEvent> eventCaptor = ArgumentCaptor.forClass(TransactionInitiatedEvent.class);
        verify(outboxService).enqueue(eq("transaction.initiated"), isNull(), eventCaptor.capture());
        assertThat(eventCaptor.getValue().getSenderAccountNumber()).isEqualTo("111111111111");
        assertThat(eventCaptor.getValue().getAmount()).isEqualByComparingTo("50.00");
    }

    @Test
    void transfer_returnsExistingTransactionWhenIdempotencyKeyAlreadyUsed() {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", "idem-1");
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "a@x.com"));
        when(transactionRepository.findByIdempotencyKey("idem-1")).thenReturn(Optional.of(transaction));

        TransactionResponse response = transactionService.transfer(request, OWNER_USER_ID);

        assertThat(response.getId()).isEqualTo("txn-1");
        verify(accountServiceClient, never()).deductBalance(any(), any());
        verify(transactionRepository, never()).save(any());
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }

    @Test
    void transfer_deniesWhenSenderAccountBelongsToAnotherUser() {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", "victim-user", "v@x.com"));

        assertThatThrownBy(() -> transactionService.transfer(request, "attacker-user"))
                .isInstanceOf(AccessDeniedException.class);

        verify(accountServiceClient, never()).deductBalance(any(), any());
        verify(transactionRepository, never()).save(any());
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }

    @Test
    void transfer_deniesWhenIdempotencyKeyBelongsToAnotherUsersTransaction() {
        TransferRequest request = new TransferRequest("333333333333", "222222222222", new BigDecimal("50.00"), "Rent", "idem-1");
        when(accountServiceClient.getAccount("333333333333")).thenReturn(accountResponse("333333333333", "other-user", "o@x.com"));
        when(transactionRepository.findByIdempotencyKey("idem-1")).thenReturn(Optional.of(transaction)); // owned by user-1

        assertThatThrownBy(() -> transactionService.transfer(request, "other-user"))
                .isInstanceOf(AccessDeniedException.class);

        verify(accountServiceClient, never()).deductBalance(any(), any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void transfer_propagatesErrorAndDoesNotDeductWhenReceiverAccountLookupFails() {
        TransferRequest request = new TransferRequest("111111111111", "999999999999", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "a@x.com"));
        when(accountServiceClient.getAccount("999999999999")).thenThrow(new RuntimeException("Account not found"));

        assertThatThrownBy(() -> transactionService.transfer(request, OWNER_USER_ID))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Account not found");

        verify(accountServiceClient, never()).deductBalance(any(), any());
        verify(transactionRepository, never()).save(any());
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }

    @Test
    void transfer_rejectsWhenReceiverAccountLookupReturnsNothing() {
        TransferRequest request = new TransferRequest("111111111111", "999999999999", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "a@x.com"));
        when(accountServiceClient.getAccount("999999999999")).thenReturn(null);

        assertThatThrownBy(() -> transactionService.transfer(request, OWNER_USER_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Receiver account not found");

        verify(accountServiceClient, never()).deductBalance(any(), any());
    }

    @Test
    void transfer_rejectsTransferToSameAccount() {
        TransferRequest request = new TransferRequest("111111111111", "111111111111", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "a@x.com"));

        assertThatThrownBy(() -> transactionService.transfer(request, OWNER_USER_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be different");

        verify(accountServiceClient, never()).deductBalance(any(), any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void transfer_propagatesErrorAndDoesNotDeductWhenSenderAccountLookupFails() {
        TransferRequest request = new TransferRequest("999999999999", "222222222222", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("999999999999")).thenThrow(new RuntimeException("Account not found"));

        assertThatThrownBy(() -> transactionService.transfer(request, OWNER_USER_ID))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Account not found");

        verify(accountServiceClient, never()).deductBalance(any(), any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void transfer_savesTransactionAndQueuesInitiatedEventInOneTransaction() {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "a@x.com"));
        when(accountServiceClient.getAccount("222222222222")).thenReturn(accountResponse("222222222222", "user-2", "b@x.com"));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));

        transactionService.transfer(request, OWNER_USER_ID);

        // Both writes happen inside the single execute() callback, so they commit or roll back together
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(transactionTemplate, transactionRepository, outboxService);
        order.verify(transactionTemplate).execute(any());
        order.verify(transactionRepository).save(any(Transaction.class));
        order.verify(outboxService).enqueue(eq("transaction.initiated"), isNull(), any());
    }

    @Test
    void transfer_propagatesOutboxFailureSoTheTransactionIsNotReportedAsStarted() {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", null);
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "a@x.com"));
        when(accountServiceClient.getAccount("222222222222")).thenReturn(accountResponse("222222222222", "user-2", "b@x.com"));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        org.mockito.Mockito.doThrow(new RuntimeException("outbox insert failed"))
                .when(outboxService).enqueue(eq("transaction.initiated"), any(), any());

        assertThatThrownBy(() -> transactionService.transfer(request, OWNER_USER_ID))
                .hasMessage("outbox insert failed");
    }

    // --- getTransactionById ---

    @Test
    void getTransactionById_returnsForOwner() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        TransactionResponse response = transactionService.getTransactionById("txn-1", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER"));

        assertThat(response.getId()).isEqualTo("txn-1");
    }

    @Test
    void getTransactionById_allowsAdminForOthersTransaction() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        TransactionResponse response = transactionService.getTransactionById("txn-1", authenticationAs("admin-1", "ROLE_ADMIN"));

        assertThat(response.getId()).isEqualTo("txn-1");
    }

    @Test
    void getTransactionById_deniesNonOwnerNonAdmin() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        assertThatThrownBy(() -> transactionService.getTransactionById("txn-1", authenticationAs("other-user", "ROLE_CUSTOMER")))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void getTransactionById_throwsWhenNotFound() {
        when(transactionRepository.findById("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> transactionService.getTransactionById("missing", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Transaction not found");
    }

    // --- getTransactionHistory ---

    @Test
    void getTransactionHistory_returnsForAccountOwner() {
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "john@example.com"));
        when(transactionRepository.findBySenderAccountNumberOrReceiverAccountNumberOrderByCreatedAtDesc("111111111111", "111111111111"))
                .thenReturn(List.of(transaction));

        List<TransactionResponse> responses = transactionService.getTransactionHistory("111111111111", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER"));

        assertThat(responses).hasSize(1);
    }

    @Test
    void getTransactionHistory_deniesAccessForNonOwnerNonAdmin() {
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", "someone-else", "x@example.com"));

        assertThatThrownBy(() -> transactionService.getTransactionHistory("111111111111", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER")))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void getTransactionHistory_adminBypassesOwnershipCheck() {
        when(transactionRepository.findBySenderAccountNumberOrReceiverAccountNumberOrderByCreatedAtDesc("111111111111", "111111111111"))
                .thenReturn(List.of(transaction));

        List<TransactionResponse> responses = transactionService.getTransactionHistory("111111111111", authenticationAs("admin-1", "ROLE_ADMIN"));

        assertThat(responses).hasSize(1);
        verify(accountServiceClient, never()).getAccount(any());
    }

    // --- verifyOTP ---

    @Test
    void verifyOTP_completesTransactionWhenOtpMatches() {
        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("verification:otp:txn-1")).thenReturn("123456");
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "sender@example.com"));
        when(accountServiceClient.getAccount("222222222222")).thenReturn(accountResponse("222222222222", "user-2", "receiver@example.com"));

        TransactionResponse response = transactionService.verifyOTP("txn-1", "123456", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER"));

        assertThat(response.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        verify(redisTemplate).delete("verification:otp:txn-1");
        ArgumentCaptor<TransactionCompletedEvent> eventCaptor = ArgumentCaptor.forClass(TransactionCompletedEvent.class);
        verify(outboxService).enqueue(eq("transaction.completed"), isNull(), eventCaptor.capture());
        assertThat(eventCaptor.getValue().getSenderEmail()).isEqualTo("sender@example.com");
    }

    @Test
    void verifyOTP_compensatesWhenOtpExpired() {
        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("verification:otp:txn-1")).thenReturn(null);
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "sender@example.com"));

        TransactionResponse response = transactionService.verifyOTP("txn-1", "123456", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER"));

        assertThat(response.getStatus()).isEqualTo(TransactionStatus.FLAGGED);
        verify(accountServiceClient).creditBalance("111111111111", new BigDecimal("100.00"), "refund:txn-1");
        verify(outboxService).enqueue(eq("transaction.refunded"), isNull(), any());
    }

    @Test
    void verifyOTP_blocksAccountAndCompensatesOnMismatch() {
        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("verification:otp:txn-1")).thenReturn("999999");
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount("111111111111")).thenReturn(accountResponse("111111111111", OWNER_USER_ID, "sender@example.com"));

        TransactionResponse response = transactionService.verifyOTP("txn-1", "000000", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER"));

        assertThat(response.getStatus()).isEqualTo(TransactionStatus.FLAGGED);
        verify(redisTemplate).delete("verification:otp:txn-1");
        verify(outboxService).enqueue(eq("fraud.detected"), eq("111111111111"), any());
        verify(outboxService).enqueue(eq("transaction.refunded"), isNull(), any());
        verify(accountServiceClient).creditBalance("111111111111", new BigDecimal("100.00"), "refund:txn-1");
    }

    @Test
    void verifyOTP_shortCircuitsWhenNotPendingVerification() {
        transaction.setStatus(TransactionStatus.COMPLETED);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        TransactionResponse response = transactionService.verifyOTP("txn-1", "123456", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER"));

        assertThat(response.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        verify(redisTemplate, never()).opsForValue();
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void verifyOTP_deniesNonOwner() {
        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        assertThatThrownBy(() -> transactionService.verifyOTP("txn-1", "123456", authenticationAs("other-user", "ROLE_CUSTOMER")))
                .isInstanceOf(AccessDeniedException.class);
    }

    // --- processDeposit ---

    @Test
    void processDeposit_creditsBalanceAndSavesCompletedTransaction() {
        when(transactionRepository.findByIdempotencyKey("payment:pay-1")).thenReturn(Optional.empty());

        transactionService.processDeposit("pay-1", "111111111111", OWNER_USER_ID, new BigDecimal("75.00"), "pi_123");

        verify(accountServiceClient).creditBalance("111111111111", new BigDecimal("75.00"), "payment:pay-1");
        ArgumentCaptor<Transaction> captor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionRepository).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        assertThat(captor.getValue().getType()).isEqualTo(TransactionType.DEPOSIT);
        assertThat(captor.getValue().getIdempotencyKey()).isEqualTo("payment:pay-1");
    }

    @Test
    void processDeposit_skipsWhenAlreadyRecorded() {
        when(transactionRepository.findByIdempotencyKey("payment:pay-1")).thenReturn(Optional.of(transaction));

        transactionService.processDeposit("pay-1", "111111111111", OWNER_USER_ID, new BigDecimal("75.00"), "pi_123");

        verify(accountServiceClient, never()).creditBalance(any(), any(), any());
        verify(transactionRepository, never()).save(any());
    }

    // --- processCleanResult ---

    @Test
    void processCleanResult_completesTransactionWhenProcessing() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount(anyString())).thenReturn(accountResponse("x", "y", "x@example.com"));

        transactionService.processCleanResult("txn-1");

        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        verify(outboxService).enqueue(eq("transaction.completed"), isNull(), any());
    }

    @Test
    void processCleanResult_skipsWhenNotProcessing() {
        transaction.setStatus(TransactionStatus.COMPLETED);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        transactionService.processCleanResult("txn-1");

        verify(transactionRepository, never()).save(any());
        verify(outboxService, never()).enqueue(eq("transaction.completed"), any(), any());
    }

    @Test
    void processCleanResult_stillPublishesCompletedEventWhenEmailLookupFails() {
        // A failed email lookup must not stop transaction.completed - that event is what credits the receiver
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount(anyString())).thenThrow(new RuntimeException("account-service unavailable"));

        transactionService.processCleanResult("txn-1");

        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        ArgumentCaptor<TransactionCompletedEvent> captor = ArgumentCaptor.forClass(TransactionCompletedEvent.class);
        verify(outboxService).enqueue(eq("transaction.completed"), isNull(), captor.capture());
        assertThat(captor.getValue().getReceiverAccountNumber()).isEqualTo("222222222222");
        assertThat(captor.getValue().getSenderEmail()).isNull();
        assertThat(captor.getValue().getReceiverEmail()).isNull();
    }

    // --- processFraudCheckFailure ---

    @Test
    void processFraudCheckFailure_compensatesWhenProcessing() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount(anyString())).thenReturn(accountResponse("x", "y", "x@example.com"));

        transactionService.processFraudCheckFailure("txn-1", "account service timeout");

        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.FLAGGED);
        verify(accountServiceClient).creditBalance("111111111111", new BigDecimal("100.00"), "refund:txn-1");
        verify(outboxService).enqueue(eq("transaction.refunded"), isNull(), any());
    }

    @Test
    void processFraudCheckFailure_skipsWhenNotProcessing() {
        transaction.setStatus(TransactionStatus.FAILED);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        transactionService.processFraudCheckFailure("txn-1", "reason");

        verify(accountServiceClient, never()).creditBalance(any(), any(), any());
    }

    @Test
    void processFraudCheckFailure_retryAfterSaveFailureReusesSameRefundReference() {
        // First attempt: refund applied, then the status save fails. The retry sees PROCESSING again and refunds
        // again - but with the same reference, so account-service applies it only once.
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class)))
                .thenThrow(new RuntimeException("db connection lost"))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount(anyString())).thenReturn(accountResponse("x", "y", "x@example.com"));

        assertThatThrownBy(() -> transactionService.processFraudCheckFailure("txn-1", "timeout"))
                .hasMessage("db connection lost");
        transaction.setStatus(TransactionStatus.PROCESSING); // the failed save never persisted FLAGGED
        transactionService.processFraudCheckFailure("txn-1", "timeout");

        verify(accountServiceClient, times(2)).creditBalance("111111111111", new BigDecimal("100.00"), "refund:txn-1");
        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.FLAGGED);
        verify(outboxService).enqueue(eq("transaction.refunded"), isNull(), any());
    }

    @Test
    void processFraudCheckFailure_stillRefundsAndNotifiesWhenEmailLookupFails() {
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount(anyString())).thenThrow(new RuntimeException("account-service unavailable"));

        transactionService.processFraudCheckFailure("txn-1", "timeout");

        verify(accountServiceClient).creditBalance("111111111111", new BigDecimal("100.00"), "refund:txn-1");
        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.FLAGGED);
        verify(outboxService).enqueue(eq("transaction.refunded"), isNull(), any());
    }

    // --- handleOtpExpired ---

    @Test
    void handleOtpExpired_compensatesWhenPendingVerification() {
        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(accountServiceClient.getAccount(anyString())).thenReturn(accountResponse("x", "y", "x@example.com"));

        transactionService.handleOtpExpired("txn-1");

        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.FLAGGED);
        verify(outboxService).enqueue(eq("transaction.refunded"), isNull(), any());
    }

    @Test
    void handleOtpExpired_skipsWhenNotPendingVerification() {
        transaction.setStatus(TransactionStatus.COMPLETED);
        when(transactionRepository.findById("txn-1")).thenReturn(Optional.of(transaction));

        transactionService.handleOtpExpired("txn-1");

        verify(transactionRepository, never()).save(any());
    }

    @Test
    void handleOtpExpired_doesNothingWhenTransactionMissing() {
        when(transactionRepository.findById("missing")).thenReturn(Optional.empty());

        transactionService.handleOtpExpired("missing");

        verify(transactionRepository, never()).save(any());
    }
}
