package com.banking.paymentservice.controller;

import com.banking.paymentservice.config.SecurityConfig;
import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.dto.PaymentOrderResponse;
import com.banking.paymentservice.dto.PaymentStatusResponse;
import com.banking.paymentservice.entity.PaymentStatus;
import com.banking.paymentservice.service.PaymentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.Authentication;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(PaymentController.class)
@Import(SecurityConfig.class)
class PaymentControllerTest {

    @Autowired
    private WebApplicationContext webApplicationContext;

    private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @MockitoBean
    private PaymentService paymentService;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    // --- POST /create-order ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void createPaymentOrder_returnsCreatedForAuthenticatedCustomer() throws Exception {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("123456789012");
        request.setAmount(new BigDecimal("50.00"));
        request.setDescription("Groceries");

        PaymentOrderResponse response = new PaymentOrderResponse(
                "pay-1", "pi_123", new BigDecimal("50.00"), "usd", "CREATED", "secret_abc");
        when(paymentService.createPaymentOrder(any(CreatePaymentRequest.class), eq("user-1")))
                .thenReturn(response);

        mockMvc.perform(post("/api/v1/payments/create-order")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request))
                        .with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.paymentId").value("pay-1"))
                .andExpect(jsonPath("$.clientSecret").value("secret_abc"))
                .andExpect(jsonPath("$.status").value("CREATED"));
    }

    private org.springframework.test.web.servlet.ResultActions postOrder(String amount) throws Exception {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("123456789012");
        request.setAmount(new BigDecimal(amount));
        return mockMvc.perform(post("/api/v1/payments/create-order")
                .contentType("application/json")
                .content(objectMapper.writeValueAsString(request))
                .with(csrf()));
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void createPaymentOrder_returns400ForMoreThanTwoDecimalPlaces() throws Exception {
        postOrder("10.999").andExpect(status().isBadRequest());

        verify(paymentService, never()).createPaymentOrder(any(), any());
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void createPaymentOrder_returns400BelowStripeMinimum() throws Exception {
        postOrder("0.49").andExpect(status().isBadRequest());

        verify(paymentService, never()).createPaymentOrder(any(), any());
    }

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void createPaymentOrder_acceptsStripeMinimumAmount() throws Exception {
        postOrder("0.50").andExpect(status().isCreated());

        verify(paymentService).createPaymentOrder(any(CreatePaymentRequest.class), eq("user-1"));
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void createPaymentOrder_returns400ForInvalidRequest() throws Exception {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("");
        request.setAmount(new BigDecimal("-5.00"));

        mockMvc.perform(post("/api/v1/payments/create-order")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request))
                        .with(csrf()))
                .andExpect(status().isBadRequest());

        verify(paymentService, never()).createPaymentOrder(any(), any());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void createPaymentOrder_returns403ForNonCustomerRole() throws Exception {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("123456789012");
        request.setAmount(new BigDecimal("50.00"));

        mockMvc.perform(post("/api/v1/payments/create-order")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request))
                        .with(csrf()))
                .andExpect(status().isForbidden());

        verify(paymentService, never()).createPaymentOrder(any(), any());
    }

    @Test
    void createPaymentOrder_returns401WhenUnauthenticated() throws Exception {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAccountNumber("123456789012");
        request.setAmount(new BigDecimal("50.00"));

        mockMvc.perform(post("/api/v1/payments/create-order")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request))
                        .with(csrf()))
                .andExpect(status().isUnauthorized());
    }

    // --- GET /{paymentId} ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void getPayment_returnsPaymentForAuthenticatedUser() throws Exception {
        PaymentStatusResponse response = new PaymentStatusResponse(
                "pay-1", "pi_123", "123456789012", new BigDecimal("50.00"), "usd",
                PaymentStatus.CREATED, "Groceries", null, null, null);
        when(paymentService.getPayment(eq("pay-1"), any(Authentication.class))).thenReturn(response);

        mockMvc.perform(get("/api/v1/payments/pay-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value("pay-1"))
                .andExpect(jsonPath("$.status").value("CREATED"));
    }

    @Test
    void getPayment_returns401WhenUnauthenticated() throws Exception {
        mockMvc.perform(get("/api/v1/payments/pay-1"))
                .andExpect(status().isUnauthorized());

        verify(paymentService, never()).getPayment(any(), any());
    }

    // --- POST /webhook ---

    @Test
    void handleWebHook_isAccessibleWithoutAuthenticationAndDelegatesToService() throws Exception {
        mockMvc.perform(post("/api/v1/payments/webhook")
                        .header("Stripe-Signature", "t=1,v1=abc")
                        .contentType("application/json")
                        .content("{\"type\":\"payment_intent.succeeded\"}")
                        .with(csrf()))
                .andExpect(status().isOk());

        verify(paymentService).handleWebHook(eq("{\"type\":\"payment_intent.succeeded\"}"), eq("t=1,v1=abc"));
    }

    @Test
    void handleWebHook_returns400WhenSignatureHeaderMissing() throws Exception {
        mockMvc.perform(post("/api/v1/payments/webhook")
                        .contentType("application/json")
                        .content("{}")
                        .with(csrf()))
                .andExpect(status().isBadRequest());

        verify(paymentService, never()).handleWebHook(any(), any());
    }

    @Test
    void handleWebHook_returns400WhenSignatureInvalid() throws Exception {
        org.mockito.Mockito.doThrow(new com.banking.paymentservice.service.InvalidWebhookSignatureException("bad", null))
                .when(paymentService).handleWebHook(any(), any());

        mockMvc.perform(post("/api/v1/payments/webhook")
                        .header("Stripe-Signature", "t=1,v1=forged")
                        .contentType("application/json")
                        .content("{}")
                        .with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void handleWebHook_returns500WhenProcessingFailsSoStripeRetries() throws Exception {
        org.mockito.Mockito.doThrow(new RuntimeException("db connection lost"))
                .when(paymentService).handleWebHook(any(), any());

        mockMvc.perform(post("/api/v1/payments/webhook")
                        .header("Stripe-Signature", "t=1,v1=abc")
                        .contentType("application/json")
                        .content("{}")
                        .with(csrf()))
                .andExpect(status().isInternalServerError());
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor csrf() {
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf();
    }
}
