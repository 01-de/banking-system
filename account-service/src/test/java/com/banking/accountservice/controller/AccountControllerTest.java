package com.banking.accountservice.controller;

import com.banking.accountservice.config.SecurityConfig;
import com.banking.accountservice.dto.AccountResponse;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.entity.AccountStatus;
import com.banking.accountservice.entity.AccountType;
import com.banking.accountservice.service.AccountService;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AccountController.class)
@Import(SecurityConfig.class)
class AccountControllerTest {

    @Autowired
    private WebApplicationContext webApplicationContext;

    private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @MockitoBean
    private AccountService accountService;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    private AccountResponse sampleResponse() {
        return new AccountResponse("acc-1", "user-1", "John Doe", "123456789012", "john@example.com",
                "+1234567890", AccountType.SAVINGS, AccountStatus.ACTIVE, new BigDecimal("500.00"), new BigDecimal("100000"));
    }

    // --- POST / (create account) ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void createAccount_returns201ForAuthenticatedCustomer() throws Exception {
        CreateAccountRequest request = new CreateAccountRequest("John Doe", "john@example.com", "+1234567890",
                AccountType.SAVINGS, new BigDecimal("500.00"));
        when(accountService.createAccount(any(CreateAccountRequest.class), eq("user-1"))).thenReturn(sampleResponse());

        mockMvc.perform(post("/api/v1/accounts")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accountNumber").value("123456789012"));
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void createAccount_returns400ForInvalidRequest() throws Exception {
        CreateAccountRequest request = new CreateAccountRequest("", "not-an-email", "", null, new BigDecimal("-1"));

        mockMvc.perform(post("/api/v1/accounts")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verify(accountService, never()).createAccount(any(), any());
    }

    @Test
    void createAccount_returns401WhenUnauthenticated() throws Exception {
        CreateAccountRequest request = new CreateAccountRequest("John Doe", "john@example.com", "+1234567890",
                AccountType.SAVINGS, new BigDecimal("500.00"));

        mockMvc.perform(post("/api/v1/accounts")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }

    // --- GET / (my accounts) ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void getMyAccounts_returns200WithList() throws Exception {
        when(accountService.getMyAccounts(any(Authentication.class))).thenReturn(List.of(sampleResponse()));

        mockMvc.perform(get("/api/v1/accounts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].accountNumber").value("123456789012"));
    }

    // --- GET /{accountNumber} ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void getAccount_returns200() throws Exception {
        when(accountService.getAccount(eq("123456789012"), any(Authentication.class))).thenReturn(sampleResponse());

        mockMvc.perform(get("/api/v1/accounts/123456789012"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountHolderName").value("John Doe"));
    }

    // --- GET /{accountNumber}/balance ---

    @Test
    @WithMockUser(username = "user-1", roles = "CUSTOMER")
    void getBalance_returns200() throws Exception {
        when(accountService.getBalance(eq("123456789012"), any(Authentication.class))).thenReturn(new BigDecimal("500.00"));

        mockMvc.perform(get("/api/v1/accounts/123456789012/balance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").value(500.00));
    }

    // --- PUT /{accountNumber}/block ---

    @Test
    @WithMockUser(roles = "ADMIN")
    void blockAccount_returns200ForAdmin() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/block"))
                .andExpect(status().isOk());

        verify(accountService).blockAccount("123456789012");
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void blockAccount_returns403ForNonAdmin() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/block"))
                .andExpect(status().isForbidden());

        verify(accountService, never()).blockAccount(any());
    }

    // --- PUT /{accountNumber}/unblock ---

    @Test
    @WithMockUser(roles = "ADMIN")
    void unblockAccount_returns200ForAdmin() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/unblock"))
                .andExpect(status().isOk());

        verify(accountService).unblockAccount("123456789012");
    }

    // --- PUT /{accountNumber}/deduct (service-to-service) ---

    @Test
    @WithMockUser(roles = "SERVICE")
    void deductBalance_returns200ForServiceRole() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/deduct").param("amount", "50.00"))
                .andExpect(status().isOk());

        verify(accountService).deductBalance("123456789012", new BigDecimal("50.00"));
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void deductBalance_returns403ForNonServiceRole() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/deduct").param("amount", "50.00"))
                .andExpect(status().isForbidden());

        verify(accountService, never()).deductBalance(any(), any());
    }

    // --- PUT /{accountNumber}/credit (service-to-service) ---

    @Test
    @WithMockUser(roles = "SERVICE")
    void creditBalance_returns200ForServiceRole() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/credit").param("amount", "50.00"))
                .andExpect(status().isOk());

        verify(accountService).creditBalance("123456789012", new BigDecimal("50.00"));
        verify(accountService, never()).creditForTransaction(any(), any(), any());
    }

    @Test
    @WithMockUser(roles = "SERVICE")
    void creditBalance_withReferenceIdCreditsIdempotently() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/credit")
                        .param("amount", "50.00")
                        .param("referenceId", "refund:txn-1"))
                .andExpect(status().isOk());

        verify(accountService).creditForTransaction("refund:txn-1", "123456789012", new BigDecimal("50.00"));
        verify(accountService, never()).creditBalance(any(), any());
    }

    @Test
    @WithMockUser(roles = "SERVICE")
    void creditBalance_withAlreadyUsedReferenceIdReturns200WithoutCreditingAgain() throws Exception {
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataIntegrityViolationException("duplicate key"))
                .when(accountService).creditForTransaction("refund:txn-1", "123456789012", new BigDecimal("50.00"));

        mockMvc.perform(put("/api/v1/accounts/123456789012/credit")
                        .param("amount", "50.00")
                        .param("referenceId", "refund:txn-1"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(org.hamcrest.Matchers.containsString("already credited")));

        verify(accountService, never()).creditBalance(any(), any());
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void creditBalance_returns403ForNonServiceRoleEvenWithReferenceId() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/123456789012/credit")
                        .param("amount", "50.00")
                        .param("referenceId", "refund:txn-1"))
                .andExpect(status().isForbidden());

        verify(accountService, never()).creditForTransaction(any(), any(), any());
    }
}
