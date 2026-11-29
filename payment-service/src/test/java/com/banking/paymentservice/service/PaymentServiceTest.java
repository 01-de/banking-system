package com.banking.paymentservice.service;

import com.banking.paymentservice.client.AccountServiceClient;
import com.banking.paymentservice.dto.AccountResponse;
import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.dto.PaymentOrderResponse;
import com.banking.paymentservice.dto.PaymentStatusResponse;
import com.banking.paymentservice.entity.Payment;
import com.banking.paymentservice.entity.PaymentStatus;
import com.banking.paymentservice.outbox.OutboxService;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.PaymentIntent;
import com.stripe.net.Webhook;
import com.stripe.param.PaymentIntentCreateParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {

    private static final String OWNER_USER_ID = "user-1";

    @Mock
    private com.banking.paymentservice.repository.PaymentRepository paymentRepository;

    @Mock
    private OutboxService outboxService;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private AccountServiceClient accountServiceClient;

    @InjectMocks
    private PaymentService paymentService;

    private Payment payment;

    private MockedStatic<PaymentIntent> paymentIntentStatic;
    private MockedStatic<Webhook> webhookStatic;

    private Authentication authenticationAs(String userId, String... roles) {
        Authentication authentication = mock(Authentication.class);
        org.mockito.Mockito.lenient().when(authentication.getName()).thenReturn(userId);
        List<GrantedAuthority> authorities = List.of(roles).stream()
                .map(SimpleGrantedAuthority::new)
                .map(GrantedAuthority.class::cast)
                .toList();
        org.mockito.Mockito.lenient().doReturn(authorities).when(authentication).getAuthorities();
        return authentication;
    }

    @BeforeEach
    void setUp() {
        // Run transaction callbacks inline; atomicity is covered by the outbox integration test against Postgres
        org.mockito.Mockito.lenient().doAnswer(invocation -> {
            invocation.<java.util.function.Consumer<org.springframework.transaction.TransactionStatus>>getArgument(0).accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
        ReflectionTestUtils.setField(paymentService, "webhookSecret", "whsec_test");
        ReflectionTestUtils.setField(paymentService, "secretKey", "sk_test");

        payment = new Payment();
        payment.setId("pay-1");
        payment.setStripePaymentIntentId("pi_123");
        payment.setUserId(OWNER_USER_ID);
        payment.setAccountNumber("123456789012");
        payment.setAmount(new BigDecimal("100.00"));
        payment.setCurrency("usd");
        payment.setStatus(PaymentStatus.CREATED);
    }

    @AfterEach
    void tearDown() {
        if (paymentIntentStatic != null) {
            paymentIntentStatic.close();
        }
        if (webhookStatic != null) {
            webhookStatic.close();
        }
    }

    // --- createPaymentOrder ---

    @Test
    void createPaymentOrder_convertsAmountToCentsAndSavesCreatedPayment() throws Exception {
        paymentIntentStatic = mockStatic(PaymentIntent.class);
        PaymentIntent stripeIntent = mock(PaymentIntent.class);
        when(stripeIntent.getId()).thenReturn("pi_new");
        when(stripeIntent.getClientSecret()).thenReturn("secret_abc");

        ArgumentCaptor<PaymentIntentCreateParams> paramsCaptor = ArgumentCaptor.forClass(PaymentIntentCreateParams.class);
        paymentIntentStatic.when(() -> PaymentIntent.create(paramsCaptor.capture())).thenReturn(stripeIntent);

        when(paymentRepository.save(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("123456789012");
        request.setAmount(new BigDecimal("25.50"));
        request.setDescription("Rent payment");

        PaymentOrderResponse response = paymentService.createPaymentOrder(request, OWNER_USER_ID);

        assertThat(paramsCaptor.getValue().getAmount()).isEqualTo(2550L);
        assertThat(paramsCaptor.getValue().getCurrency()).isEqualTo("usd");
        assertThat(paramsCaptor.getValue().getDescription()).isEqualTo("Rent payment");

        assertThat(response.getStripePaymentIntentId()).isEqualTo("pi_new");
        assertThat(response.getClientSecret()).isEqualTo("secret_abc");
        assertThat(response.getStatus()).isEqualTo("CREATED");
        assertThat(response.getAmount()).isEqualByComparingTo("25.50");

        ArgumentCaptor<Payment> paymentCaptor = ArgumentCaptor.forClass(Payment.class);
        verify(paymentRepository).save(paymentCaptor.capture());
        assertThat(paymentCaptor.getValue().getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(paymentCaptor.getValue().getUserId()).isEqualTo(OWNER_USER_ID);
        assertThat(paymentCaptor.getValue().getAccountNumber()).isEqualTo("123456789012");
    }

    @Test
    void createPaymentOrder_refusesToSilentlyDropFractionsOfACent() {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("123456789012");
        request.setAmount(new BigDecimal("10.999")); // bypassing controller validation

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> paymentService.createPaymentOrder(request, OWNER_USER_ID))
                .isInstanceOf(ArithmeticException.class);
        verify(paymentRepository, never()).save(any());
    }

    @Test
    void createPaymentOrder_omitsDescriptionWhenBlank() throws Exception {
        paymentIntentStatic = mockStatic(PaymentIntent.class);
        PaymentIntent stripeIntent = mock(PaymentIntent.class);
        when(stripeIntent.getId()).thenReturn("pi_new");
        when(stripeIntent.getClientSecret()).thenReturn("secret_abc");

        ArgumentCaptor<PaymentIntentCreateParams> paramsCaptor = ArgumentCaptor.forClass(PaymentIntentCreateParams.class);
        paymentIntentStatic.when(() -> PaymentIntent.create(paramsCaptor.capture())).thenReturn(stripeIntent);
        when(paymentRepository.save(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("123456789012");
        request.setAmount(new BigDecimal("10.00"));
        request.setDescription("   ");

        paymentService.createPaymentOrder(request, OWNER_USER_ID);

        assertThat(paramsCaptor.getValue().getDescription()).isNull();
    }

    // --- getPayment ---

    @Test
    void getPayment_returnsMappedResponseForOwner() {
        when(paymentRepository.findById("pay-1")).thenReturn(Optional.of(payment));

        PaymentStatusResponse response = paymentService.getPayment("pay-1", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER"));

        assertThat(response.getPaymentId()).isEqualTo("pay-1");
        assertThat(response.getAccountNumber()).isEqualTo("123456789012");
        assertThat(response.getStatus()).isEqualTo(PaymentStatus.CREATED);
    }

    @Test
    void getPayment_allowsAdminToAccessOthersPayment() {
        when(paymentRepository.findById("pay-1")).thenReturn(Optional.of(payment));

        PaymentStatusResponse response = paymentService.getPayment("pay-1", authenticationAs("some-admin", "ROLE_ADMIN"));

        assertThat(response.getPaymentId()).isEqualTo("pay-1");
    }

    @Test
    void getPayment_deniesAccessToNonOwnerNonAdmin() {
        when(paymentRepository.findById("pay-1")).thenReturn(Optional.of(payment));

        assertThatThrownBy(() -> paymentService.getPayment("pay-1", authenticationAs("other-user", "ROLE_CUSTOMER")))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void getPayment_throwsWhenNotFound() {
        when(paymentRepository.findById("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> paymentService.getPayment("missing", authenticationAs(OWNER_USER_ID, "ROLE_CUSTOMER")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Payment not found");
    }

    // --- handleWebHook ---

    @Test
    void handleWebHook_rejectsInvalidSignatureWithoutTouchingPayments() {
        webhookStatic = mockStatic(Webhook.class);
        webhookStatic.when(() -> Webhook.constructEvent(anyString(), anyString(), anyString()))
                .thenThrow(new SignatureVerificationException("bad signature", "sig"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> paymentService.handleWebHook("payload", "bad-sig"))
                .isInstanceOf(InvalidWebhookSignatureException.class);

        verify(paymentRepository, never()).save(any());
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }

    @Test
    void handleWebHook_marksPaymentCompletedAndPublishesEventOnSuccess() throws Exception {
        webhookStatic = mockStatic(Webhook.class);
        Event event = mock(Event.class);
        when(event.getType()).thenReturn("payment_intent.succeeded");

        PaymentIntent stripeIntent = mock(PaymentIntent.class);
        when(stripeIntent.getId()).thenReturn("pi_123");

        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(deserializer.getObject()).thenReturn(Optional.of(stripeIntent));
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);

        webhookStatic.when(() -> Webhook.constructEvent(anyString(), anyString(), anyString())).thenReturn(event);

        when(paymentRepository.findByStripePaymentIntentId("pi_123")).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        AccountResponse accountResponse = new AccountResponse();
        accountResponse.setEmail("john@example.com");
        when(accountServiceClient.getAccount("123456789012")).thenReturn(accountResponse);

        paymentService.handleWebHook("payload", "sig");

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        verify(paymentRepository).save(payment);

        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(outboxService).enqueue(eq("payment.completed"), eq("pay-1"), payloadCaptor.capture());
        assertThat(payloadCaptor.getValue()).containsEntry("email", "john@example.com");
        assertThat(payloadCaptor.getValue()).containsEntry("paymentId", "pay-1");
    }

    @Test
    void handleWebHook_ignoresDuplicateSuccessEventForAlreadyCompletedPayment() throws Exception {
        payment.setStatus(PaymentStatus.COMPLETED);

        webhookStatic = mockStatic(Webhook.class);
        Event event = mock(Event.class);
        when(event.getType()).thenReturn("payment_intent.succeeded");

        PaymentIntent stripeIntent = mock(PaymentIntent.class);
        when(stripeIntent.getId()).thenReturn("pi_123");

        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(deserializer.getObject()).thenReturn(Optional.of(stripeIntent));
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);

        webhookStatic.when(() -> Webhook.constructEvent(anyString(), anyString(), anyString())).thenReturn(event);
        when(paymentRepository.findByStripePaymentIntentId("pi_123")).thenReturn(Optional.of(payment));

        paymentService.handleWebHook("payload", "sig");

        verify(paymentRepository, never()).save(any());
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }

    @Test
    void handleWebHook_marksPaymentFailedAndPublishesEventOnFailure() throws Exception {
        webhookStatic = mockStatic(Webhook.class);
        Event event = mock(Event.class);
        when(event.getType()).thenReturn("payment_intent.payment_failed");

        PaymentIntent stripeIntent = mock(PaymentIntent.class);
        when(stripeIntent.getId()).thenReturn("pi_123");

        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(deserializer.getObject()).thenReturn(Optional.of(stripeIntent));
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);

        webhookStatic.when(() -> Webhook.constructEvent(anyString(), anyString(), anyString())).thenReturn(event);

        when(paymentRepository.findByStripePaymentIntentId("pi_123")).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(invocation -> invocation.getArgument(0));

        AccountResponse accountResponse = new AccountResponse();
        accountResponse.setEmail("john@example.com");
        when(accountServiceClient.getAccount("123456789012")).thenReturn(accountResponse);

        paymentService.handleWebHook("payload", "sig");

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureReason()).isNotBlank();
        verify(outboxService).enqueue(eq("payment.failed"), eq("pay-1"), any());
    }

    @Test
    void handleWebHook_ignoresUnhandledEventTypes() throws Exception {
        webhookStatic = mockStatic(Webhook.class);
        Event event = mock(Event.class);
        when(event.getType()).thenReturn("payment_intent.created");

        webhookStatic.when(() -> Webhook.constructEvent(anyString(), anyString(), anyString())).thenReturn(event);

        paymentService.handleWebHook("payload", "sig");

        verify(paymentRepository, never()).save(any());
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }

    private void stubStripeEvent(String type) {
        webhookStatic = mockStatic(Webhook.class);
        Event event = mock(Event.class);
        when(event.getType()).thenReturn(type);
        PaymentIntent stripeIntent = mock(PaymentIntent.class);
        when(stripeIntent.getId()).thenReturn("pi_123");
        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(deserializer.getObject()).thenReturn(Optional.of(stripeIntent));
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);
        webhookStatic.when(() -> Webhook.constructEvent(anyString(), anyString(), anyString())).thenReturn(event);
    }

    @Test
    void handleWebHook_stillCompletesPaymentAndQueuesEventWhenEmailLookupFails() {
        stubStripeEvent("payment_intent.succeeded");
        when(paymentRepository.findByStripePaymentIntentId("pi_123")).thenReturn(Optional.of(payment));
        when(accountServiceClient.getAccount("123456789012")).thenThrow(new RuntimeException("account-service unavailable"));

        paymentService.handleWebHook("payload", "sig");

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(outboxService).enqueue(eq("payment.completed"), eq("pay-1"), payloadCaptor.capture());
        assertThat(payloadCaptor.getValue()).containsEntry("email", null);
    }

    @Test
    void handleWebHook_propagatesSaveFailureSoStripeRedelivers() {
        stubStripeEvent("payment_intent.succeeded");
        when(paymentRepository.findByStripePaymentIntentId("pi_123")).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any(Payment.class))).thenThrow(new RuntimeException("db connection lost"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> paymentService.handleWebHook("payload", "sig"))
                .hasMessage("db connection lost");
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }

    @Test
    void handleWebHook_acknowledgesUnknownPaymentIntentWithoutFailing() {
        stubStripeEvent("payment_intent.succeeded");
        when(paymentRepository.findByStripePaymentIntentId("pi_123")).thenReturn(Optional.empty());

        paymentService.handleWebHook("payload", "sig");

        verify(paymentRepository, never()).save(any());
        verify(outboxService, never()).enqueue(anyString(), any(), any());
    }
}
