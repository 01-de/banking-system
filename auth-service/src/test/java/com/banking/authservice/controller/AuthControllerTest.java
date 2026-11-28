package com.banking.authservice.controller;

import com.banking.authservice.config.SecurityConfig;
import com.banking.authservice.dto.AuthResponse;
import com.banking.authservice.dto.LoginRequest;
import com.banking.authservice.dto.RefreshRequest;
import com.banking.authservice.dto.RegisterRequest;
import com.banking.authservice.dto.ServiceTokenRequest;
import com.banking.authservice.dto.ServiceTokenResponse;
import com.banking.authservice.service.AuthService;
import com.banking.authservice.service.ServiceAuthService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AuthController.class)
@Import(SecurityConfig.class)
class AuthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private ServiceAuthService serviceAuthService;

    @Test
    void register_returns201OnSuccess() throws Exception {
        RegisterRequest request = new RegisterRequest();
        request.setEmail("jane@example.com");
        request.setPhone("+1987654321");
        request.setPassword("password123");

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated());

        verify(authService).register(any(RegisterRequest.class));
    }

    @Test
    void register_returns400ForInvalidPayload() throws Exception {
        RegisterRequest request = new RegisterRequest();
        request.setEmail("not-an-email");
        request.setPhone("");
        request.setPassword("short");

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void register_propagatesErrorWhenEmailAlreadyExists() throws Exception {
        // No @ExceptionHandler is registered for IllegalArgumentException in this service,
        // so it surfaces as a 500 rather than a 400.
        RegisterRequest request = new RegisterRequest();
        request.setEmail("jane@example.com");
        request.setPhone("+1987654321");
        request.setPassword("password123");

        doThrow(new IllegalArgumentException("A user already exists for email: jane@example.com"))
                .when(authService).register(any(RegisterRequest.class));

        assertThatThrownBy(() -> mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request))))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void login_returns200WithTokensOnSuccess() throws Exception {
        LoginRequest request = new LoginRequest();
        request.setEmail("john@example.com");
        request.setPassword("password123");

        when(authService.login(any(LoginRequest.class)))
                .thenReturn(new AuthResponse("access-token", "refresh-token", 900L, "CUSTOMER"));

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("access-token"))
                .andExpect(jsonPath("$.refreshToken").value("refresh-token"))
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
    }

    @Test
    void login_propagatesErrorForInvalidCredentials() throws Exception {
        LoginRequest request = new LoginRequest();
        request.setEmail("john@example.com");
        request.setPassword("wrong-password");

        when(authService.login(any(LoginRequest.class)))
                .thenThrow(new IllegalArgumentException("Invalid email or password"));

        assertThatThrownBy(() -> mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request))))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refresh_returns200WithNewTokens() throws Exception {
        RefreshRequest request = new RefreshRequest("old-refresh-token");

        when(authService.refresh("old-refresh-token"))
                .thenReturn(new AuthResponse("new-access-token", "new-refresh-token", 900L, "CUSTOMER"));

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("new-access-token"));
    }

    @Test
    void logout_returns204OnSuccess() throws Exception {
        RefreshRequest request = new RefreshRequest("refresh-token");

        mockMvc.perform(post("/api/v1/auth/logout")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        verify(authService).logout("refresh-token");
    }

    @Test
    void serviceToken_returns200OnValidCredentials() throws Exception {
        ServiceTokenRequest request = new ServiceTokenRequest("payment-service", "correct-secret");

        when(serviceAuthService.issueServiceToken(any(ServiceTokenRequest.class)))
                .thenReturn(new ServiceTokenResponse("service-token", 120L));

        mockMvc.perform(post("/api/v1/auth/service-token")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("service-token"));
    }

    @Test
    void serviceToken_propagatesErrorOnInvalidCredentials() throws Exception {
        ServiceTokenRequest request = new ServiceTokenRequest("payment-service", "wrong-secret");

        when(serviceAuthService.issueServiceToken(any(ServiceTokenRequest.class)))
                .thenThrow(new IllegalArgumentException("Invalid service credentials"));

        assertThatThrownBy(() -> mockMvc.perform(post("/api/v1/auth/service-token")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request))))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
