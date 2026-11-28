package com.banking.paymentservice.service;

import com.banking.paymentservice.client.AuthServiceClient;
import com.banking.paymentservice.dto.ServiceTokenRequest;
import com.banking.paymentservice.dto.ServiceTokenResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ServiceTokenProviderTest {

    private static final String CACHE_KEY = "service-token:payment-service";

    @Mock
    private AuthServiceClient authServiceClient;

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private ServiceTokenProvider serviceTokenProvider;

    @BeforeEach
    void setUp() {
        serviceTokenProvider = new ServiceTokenProvider(authServiceClient, redisTemplate);
        ReflectionTestUtils.setField(serviceTokenProvider, "serviceId", "payment-service");
        ReflectionTestUtils.setField(serviceTokenProvider, "serviceSecret", "test-secret");
    }

    @Test
    void getToken_returnsCachedTokenWithoutCallingAuthService() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(CACHE_KEY)).thenReturn("cached-token");

        String token = serviceTokenProvider.getToken();

        assertThat(token).isEqualTo("cached-token");
        verify(authServiceClient, never()).serviceToken(any());
    }

    @Test
    void getToken_fetchesAndCachesTokenOnCacheMiss() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(CACHE_KEY)).thenReturn(null);
        when(authServiceClient.serviceToken(any(ServiceTokenRequest.class)))
                .thenReturn(new ServiceTokenResponse("fresh-token", 300L));

        String token = serviceTokenProvider.getToken();

        assertThat(token).isEqualTo("fresh-token");

        ArgumentCaptor<ServiceTokenRequest> requestCaptor = ArgumentCaptor.forClass(ServiceTokenRequest.class);
        verify(authServiceClient).serviceToken(requestCaptor.capture());
        assertThat(requestCaptor.getValue().getServiceId()).isEqualTo("payment-service");
        assertThat(requestCaptor.getValue().getServiceSecret()).isEqualTo("test-secret");

        verify(valueOperations).set(eq(CACHE_KEY), eq("fresh-token"), eq(290L), eq(TimeUnit.SECONDS));
    }

    @Test
    void getToken_clampsTtlToOneSecondWhenExpiryBelowSafetyMargin() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(CACHE_KEY)).thenReturn(null);
        when(authServiceClient.serviceToken(any(ServiceTokenRequest.class)))
                .thenReturn(new ServiceTokenResponse("fresh-token", 5L));

        serviceTokenProvider.getToken();

        verify(valueOperations).set(eq(CACHE_KEY), anyString(), eq(1L), eq(TimeUnit.SECONDS));
    }
}
