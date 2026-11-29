package com.banking.transactionservice.controller;

import com.banking.transactionservice.config.SecurityConfig;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.entity.TransactionType;
import com.banking.transactionservice.service.TransactionService;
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
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(TransactionController.class)
@Import(SecurityConfig.class)
class TransactionControllerTest {

    @Autowired
    private WebApplicationContext webApplicationContext;

    private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @MockitoBean
    private TransactionService transactionService;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    private TransactionResponse sampleResponse() {
        return new TransactionResponse("txn-1", "111111111111", "222222222222", new BigDecimal("50.00"),
                TransactionType.TRANSFER, TransactionStatus.PROCESSING, "Rent", null, "ref-1", null, null);
    }

    // --- POST /transfer ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void transfer_returns201ForAuthenticatedCustomer() throws Exception {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", null);
        when(transactionService.transfer(any(TransferRequest.class), eq("user-1"))).thenReturn(sampleResponse());

        mockMvc.perform(post("/api/v1/transactions/transfer")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("txn-1"))
                .andExpect(jsonPath("$.status").value("PROCESSING"));
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void transfer_returns400ForInvalidRequest() throws Exception {
        TransferRequest request = new TransferRequest("", "", new BigDecimal("-5.00"), null, null);

        mockMvc.perform(post("/api/v1/transactions/transfer")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verify(transactionService, never()).transfer(any(), any());
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void transfer_returns400ForMoreThanTwoDecimalPlaces() throws Exception {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("10.999"), "Rent", null);

        mockMvc.perform(post("/api/v1/transactions/transfer")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verify(transactionService, never()).transfer(any(), any());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void transfer_returns403ForNonCustomerRole() throws Exception {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", null);

        mockMvc.perform(post("/api/v1/transactions/transfer")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isForbidden());
    }

    @Test
    void transfer_returns401WhenUnauthenticated() throws Exception {
        TransferRequest request = new TransferRequest("111111111111", "222222222222", new BigDecimal("50.00"), "Rent", null);

        mockMvc.perform(post("/api/v1/transactions/transfer")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }

    // --- GET /{transactionId} ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void getTransaction_returns200ForAuthenticatedUser() throws Exception {
        when(transactionService.getTransactionById(eq("txn-1"), any(Authentication.class))).thenReturn(sampleResponse());

        mockMvc.perform(get("/api/v1/transactions/txn-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("txn-1"));
    }

    @Test
    void getTransaction_returns401WhenUnauthenticated() throws Exception {
        mockMvc.perform(get("/api/v1/transactions/txn-1"))
                .andExpect(status().isUnauthorized());
    }

    // --- GET /history/{accountNumber} ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void getTransactionHistory_returns200WithList() throws Exception {
        when(transactionService.getTransactionHistory(eq("111111111111"), any(Authentication.class)))
                .thenReturn(List.of(sampleResponse()));

        mockMvc.perform(get("/api/v1/transactions/history/111111111111"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("txn-1"));
    }

    // --- POST /{transactionId}/verify ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void verifyOTP_returns200OnSuccess() throws Exception {
        TransactionResponse completed = new TransactionResponse("txn-1", "111111111111", "222222222222", new BigDecimal("50.00"),
                TransactionType.TRANSFER, TransactionStatus.COMPLETED, "Rent", null, "ref-1", null, null);
        when(transactionService.verifyOTP(eq("txn-1"), eq("123456"), any(Authentication.class))).thenReturn(completed);

        mockMvc.perform(post("/api/v1/transactions/txn-1/verify").param("otp", "123456"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void verifyOTP_returns401WhenUnauthenticated() throws Exception {
        mockMvc.perform(post("/api/v1/transactions/txn-1/verify").param("otp", "123456"))
                .andExpect(status().isUnauthorized());
    }
}
