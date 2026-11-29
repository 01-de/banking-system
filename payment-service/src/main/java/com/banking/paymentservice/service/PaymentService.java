package com.banking.paymentservice.service;

import com.banking.paymentservice.client.AccountServiceClient;
import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.dto.PaymentOrderResponse;
import com.banking.paymentservice.dto.PaymentStatusResponse;
import com.banking.paymentservice.entity.Payment;
import com.banking.paymentservice.entity.PaymentStatus;
import com.banking.paymentservice.outbox.OutboxService;
import com.stripe.Stripe;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import com.stripe.model.Event;
import com.stripe.model.PaymentIntent;
import com.stripe.net.Webhook;
import com.stripe.param.PaymentIntentCreateParams;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import repository.PaymentRepository;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

@Service
@Slf4j
@RequiredArgsConstructor
@EnableJpaRepositories(basePackages = {"repository", "com.banking.paymentservice.outbox"})
@EnableFeignClients(basePackages = "com.banking.paymentservice.client")
public class PaymentService {
    private static final String PAYMENT_COMPLETED_TOPIC = "payment.completed";
    private static final String PAYMENT_FAILED_TOPIC = "payment.failed";
    private static final String CURRENCY = "usd";
    private final PaymentRepository paymentRepository;
    // Status changes and their Kafka events commit together via the outbox; OutboxPublisher relays them
    private final OutboxService outboxService;
    private final TransactionTemplate transactionTemplate;
    private final AccountServiceClient accountServiceClient;
    @Value("${stripe.secret-key}")
    private String secretKey;
    @Value("${stripe.webhook-secret}")
    private String webhookSecret;

    @PostConstruct
    public void init() {
        Stripe.apiKey = secretKey;
    }

    public PaymentOrderResponse createPaymentOrder(CreatePaymentRequest request, String userId) throws StripeException {
        log.info("Creating Payment Order for account: {} amount: {}", request.getAccountNumber(), request.getAmount());
        // Exact: throws instead of silently dropping fractions of a cent (request validation already caps scale at 2)
        long convertedAmount = request.getAmount().movePointRight(2).longValueExact();

        PaymentIntentCreateParams.Builder paramsBuilder = PaymentIntentCreateParams.builder()
                .setAmount(convertedAmount)
                .setCurrency(CURRENCY);
        if (request.getDescription() != null && !request.getDescription().isBlank()) {
            paramsBuilder.setDescription(request.getDescription());
        }
        PaymentIntent paymentIntent = PaymentIntent.create(paramsBuilder.build());

        log.info("Stripe PaymentIntent created: {}", paymentIntent.getId());

        Payment payment = new Payment();
        payment.setStripePaymentIntentId(paymentIntent.getId());
        payment.setUserId(userId);
        payment.setAccountNumber(request.getAccountNumber());
        payment.setAmount(request.getAmount());
        payment.setCurrency(CURRENCY);
        payment.setStatus(PaymentStatus.CREATED);
        payment.setDescription(request.getDescription());

        Payment savedPayment = paymentRepository.save(payment);

        return new PaymentOrderResponse(savedPayment.getId(), paymentIntent.getId(), request.getAmount(), CURRENCY, "CREATED", paymentIntent.getClientSecret());
    }

    public PaymentStatusResponse getPayment(String paymentId, Authentication authentication) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new RuntimeException("Payment not found: " + paymentId));
        requireOwnerOrAdmin(payment, authentication);

        return new PaymentStatusResponse(
                payment.getId(),
                payment.getStripePaymentIntentId(),
                payment.getAccountNumber(),
                payment.getAmount(),
                payment.getCurrency(),
                payment.getStatus(),
                payment.getDescription(),
                payment.getFailureReason(),
                payment.getCreatedAt(),
                payment.getUpdatedAt()
        );
    }

    private void requireOwnerOrAdmin(Payment payment, Authentication authentication) {
        boolean isAdmin = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch("ROLE_ADMIN"::equals);
        if (isAdmin) {
            return;
        }
        if (!payment.getUserId().equals(authentication.getName())) {
            throw new AccessDeniedException("You do not have access to payment: " + payment.getId());
        }
    }

    /**
     * Throws on failure so the controller answers non-2xx and Stripe redelivers (it retries for up to 3 days).
     * Redelivery is safe: both handlers skip a payment already in the target status.
     */
    public void handleWebHook(String payload, String signature) {
        Event event;
        try {
            event = Webhook.constructEvent(payload, signature, webhookSecret);
        } catch (SignatureVerificationException e) {
            throw new InvalidWebhookSignatureException("Invalid Stripe webhook signature", e);
        }

        log.info("Received Webhook Event: {}", event.getType());
        if ("payment_intent.succeeded".equals(event.getType())) {
            handlePaymentSuccess(event);
        } else if ("payment_intent.payment_failed".equals(event.getType())) {
            handlePaymentFailure(event);
        }
    }

    private PaymentIntent deserializePaymentIntent(Event event) {
        com.stripe.model.EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        if (deserializer.getObject().isPresent()) {
            return (PaymentIntent) deserializer.getObject().get();
        }
        try {
            return (PaymentIntent) deserializer.deserializeUnsafe();
        } catch (com.stripe.exception.EventDataObjectDeserializationException e) {
            throw new IllegalStateException("Could not deserialize PaymentIntent from Stripe event " + event.getId(), e);
        }
    }

    // A PaymentIntent we never created (e.g. made in the Stripe dashboard) will never match - acknowledge it
    // instead of failing, or Stripe would keep redelivering it for days.
    private Optional<Payment> findPayment(PaymentIntent paymentIntent) {
        Optional<Payment> payment = paymentRepository.findByStripePaymentIntentId(paymentIntent.getId());
        if (payment.isEmpty()) {
            log.warn("No payment found for Stripe PaymentIntent {} - ignoring webhook", paymentIntent.getId());
        }
        return payment;
    }

    private void handlePaymentSuccess(Event event) {
        PaymentIntent paymentIntent = deserializePaymentIntent(event);
        Optional<Payment> found = findPayment(paymentIntent);
        if (found.isEmpty()) {
            return;
        }
        Payment payment = found.get();
        if (payment.getStatus() == PaymentStatus.COMPLETED) {
            log.info("Payment {} already COMPLETED - ignoring duplicate webhook delivery", payment.getId());
            return;
        }

        Map<String, Object> eventPayload = new HashMap<>();
        eventPayload.put("paymentId", payment.getId());
        eventPayload.put("userId", payment.getUserId());
        eventPayload.put("accountNumber", payment.getAccountNumber());
        eventPayload.put("amount", payment.getAmount());
        eventPayload.put("stripePaymentIntentId", paymentIntent.getId());
        eventPayload.put("email", lookupEmailForNotification(payment.getAccountNumber()));

        // COMPLETED and payment.completed (which credits the account) commit together
        payment.setStatus(PaymentStatus.COMPLETED);
        transactionTemplate.executeWithoutResult(status -> {
            paymentRepository.save(payment);
            outboxService.enqueue(PAYMENT_COMPLETED_TOPIC, payment.getId(), eventPayload);
        });
        log.info("Payment Completed: {}", payment.getId());
    }

    private void handlePaymentFailure(Event event) {
        PaymentIntent paymentIntent = deserializePaymentIntent(event);
        Optional<Payment> found = findPayment(paymentIntent);
        if (found.isEmpty()) {
            return;
        }
        Payment payment = found.get();
        if (payment.getStatus() == PaymentStatus.FAILED) {
            log.info("Payment {} already FAILED - ignoring duplicate webhook delivery", payment.getId());
            return;
        }

        Map<String, Object> eventPayload = new HashMap<>();
        eventPayload.put("paymentId", payment.getId());
        eventPayload.put("accountNumber", payment.getAccountNumber());
        eventPayload.put("amount", payment.getAmount());
        eventPayload.put("reason", "Payment Failed via Stripe");
        eventPayload.put("email", lookupEmailForNotification(payment.getAccountNumber()));

        payment.setStatus(PaymentStatus.FAILED);
        payment.setFailureReason("Payment failed via Stripe");
        transactionTemplate.executeWithoutResult(status -> {
            paymentRepository.save(payment);
            outboxService.enqueue(PAYMENT_FAILED_TOPIC, payment.getId(), eventPayload);
        });
        log.warn("Payment failed: {}", payment.getId());
    }

    // Email is only needed for the notification; notification-service skips events without one
    private String lookupEmailForNotification(String accountNumber) {
        try {
            com.banking.paymentservice.dto.AccountResponse account = accountServiceClient.getAccount(accountNumber);
            return account != null ? account.getEmail() : null;
        } catch (Exception e) {
            log.warn("Could not look up email for account {} - notification will be skipped: {}", accountNumber, e.getMessage());
            return null;
        }
    }
}
