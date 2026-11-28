package com.banking.notificationservice.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class NotificationServiceTest {

    @Mock
    private JavaMailSender mailSender;

    @InjectMocks
    private NotificationService notificationService;

    @Test
    void consumeOtpGeneration_sendsEmailWithOtpAndReason() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("transactionId", "txn-1");
        payload.put("accountNumber", "111111111111");
        payload.put("email", "john@example.com");
        payload.put("otp", "123456");
        payload.put("amount", "50.00");
        payload.put("reason", "Velocity limit reached");

        notificationService.consumeOtpGeneration(payload);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        assertThat(captor.getValue().getTo()).containsExactly("john@example.com");
        assertThat(captor.getValue().getSubject()).isEqualTo("TRANSACTION VERIFICATION REQUIRED");
        assertThat(captor.getValue().getText()).contains("123456").contains("Velocity limit reached");
    }

    @Test
    void consumeTransactionCompletion_sendsDebitAndCreditAlerts() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("senderAccountNumber", "111111111111");
        payload.put("receiverAccountNumber", "222222222222");
        payload.put("senderEmail", "sender@example.com");
        payload.put("receiverEmail", "receiver@example.com");
        payload.put("amount", "75.00");

        notificationService.consumeTransactionCompletion(payload);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, org.mockito.Mockito.times(2)).send(captor.capture());
        assertThat(captor.getAllValues()).extracting(m -> m.getTo()[0])
                .containsExactlyInAnyOrder("sender@example.com", "receiver@example.com");
        assertThat(captor.getAllValues()).extracting(SimpleMailMessage::getSubject)
                .containsExactlyInAnyOrder("DEBIT ALERT", "CREDIT ALERT");
    }

    @Test
    void consumeFraudDetected_sendsSuspiciousActivityAlert() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("accountNumber", "111111111111");
        payload.put("email", "john@example.com");
        payload.put("reason", "OTP mismatch");

        notificationService.consumeFraudDetected(payload);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        assertThat(captor.getValue().getSubject()).isEqualTo("SUSPICIOUS ACTIVITY DETECTED");
        assertThat(captor.getValue().getText()).contains("blocked").contains("OTP mismatch");
    }

    @Test
    void consumeTransactionRefunded_sendsRefundAlert() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("senderAccountNumber", "111111111111");
        payload.put("email", "john@example.com");
        payload.put("amount", "50.00");
        payload.put("reason", "OTP expired");

        notificationService.consumeTransactionRefunded(payload);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        assertThat(captor.getValue().getSubject()).isEqualTo("REFUND PROCESSED");
    }

    @Test
    void consumePaymentCompleted_sendsPaymentCompletedAlert() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("accountNumber", "111111111111");
        payload.put("email", "john@example.com");
        payload.put("amount", "50.00");
        payload.put("stripePaymentIntentId", "pi_123");

        notificationService.consumePaymentCompleted(payload);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        assertThat(captor.getValue().getSubject()).isEqualTo("PAYMENT COMPLETED");
        assertThat(captor.getValue().getText()).contains("pi_123");
    }

    @Test
    void consumePaymentFailed_sendsPaymentFailedAlert() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("accountNumber", "111111111111");
        payload.put("email", "john@example.com");
        payload.put("amount", "50.00");
        payload.put("reason", "Card declined");

        notificationService.consumePaymentFailed(payload);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        assertThat(captor.getValue().getSubject()).isEqualTo("PAYMENT FAILED");
        assertThat(captor.getValue().getText()).contains("Card declined");
    }

    @Test
    void consumePaymentFailed_skipsSendWhenEmailMissing() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("accountNumber", "111111111111");
        payload.put("email", null);
        payload.put("amount", "50.00");
        payload.put("reason", "Card declined");

        notificationService.consumePaymentFailed(payload);

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }

    @Test
    void consumePaymentFailed_swallowsExceptionWhenMailSendingFails() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("accountNumber", "111111111111");
        payload.put("email", "john@example.com");
        payload.put("amount", "50.00");
        payload.put("reason", "Card declined");
        doThrow(new MailSendException("smtp down")).when(mailSender).send(any(SimpleMailMessage.class));

        notificationService.consumePaymentFailed(payload);

        verify(mailSender).send(any(SimpleMailMessage.class));
    }

    @Test
    void consumeOtpGeneration_swallowsExceptionWhenPayloadMalformed() {
        Map<String, Object> malformedPayload = new HashMap<>();
        malformedPayload.put("transactionId", "txn-1");
        // missing "amount" -> payload.get("amount").toString() throws NPE, caught internally

        notificationService.consumeOtpGeneration(malformedPayload);

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }
}
