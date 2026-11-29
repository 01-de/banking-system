package com.banking.authservice.service;

import com.banking.authservice.dto.ServiceTokenRequest;
import com.banking.authservice.dto.ServiceTokenResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ServiceAuthServiceTest {

    @Mock
    private JwtService jwtService;

    private ServiceAuthService serviceAuthService;

    @BeforeEach
    void setUp() {
        serviceAuthService = new ServiceAuthService(jwtService);
        ReflectionTestUtils.setField(serviceAuthService, "transactionServiceSecret", "txn-secret");
        ReflectionTestUtils.setField(serviceAuthService, "fraudDetectionServiceSecret", "fraud-secret");
        ReflectionTestUtils.setField(serviceAuthService, "paymentServiceSecret", "payment-secret");
    }

    @Test
    void issueServiceToken_returnsTokenForValidTransactionServiceCredentials() {
        ServiceTokenRequest request = new ServiceTokenRequest("transaction-service", "txn-secret");
        when(jwtService.issueServiceToken("transaction-service")).thenReturn("service-token");
        when(jwtService.serviceTokenTtlSeconds()).thenReturn(120L);

        ServiceTokenResponse response = serviceAuthService.issueServiceToken(request);

        assertThat(response.getAccessToken()).isEqualTo("service-token");
        assertThat(response.getExpiresIn()).isEqualTo(120L);
    }

    @Test
    void issueServiceToken_returnsTokenForValidPaymentServiceCredentials() {
        ServiceTokenRequest request = new ServiceTokenRequest("payment-service", "payment-secret");
        when(jwtService.issueServiceToken("payment-service")).thenReturn("service-token");
        when(jwtService.serviceTokenTtlSeconds()).thenReturn(120L);

        ServiceTokenResponse response = serviceAuthService.issueServiceToken(request);

        assertThat(response.getAccessToken()).isEqualTo("service-token");
    }

    @Test
    void issueServiceToken_throwsWhenSecretIsWrong() {
        ServiceTokenRequest request = new ServiceTokenRequest("transaction-service", "wrong-secret");

        assertThatThrownBy(() -> serviceAuthService.issueServiceToken(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid service credentials");
    }

    @Test
    void issueServiceToken_throwsWhenServiceIdIsUnknown() {
        ServiceTokenRequest request = new ServiceTokenRequest("unknown-service", "any-secret");

        assertThatThrownBy(() -> serviceAuthService.issueServiceToken(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid service credentials");
    }

    @Test
    void issueServiceToken_throwsWhenSecretIsMissing() {
        ServiceTokenRequest request = new ServiceTokenRequest("transaction-service", null);

        assertThatThrownBy(() -> serviceAuthService.issueServiceToken(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid service credentials");
    }

    @Test
    void issueServiceToken_rejectsSecretThatIsOnlyAPrefixOfTheRealOne() {
        ServiceTokenRequest request = new ServiceTokenRequest("transaction-service", "txn-secre");

        assertThatThrownBy(() -> serviceAuthService.issueServiceToken(request))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
