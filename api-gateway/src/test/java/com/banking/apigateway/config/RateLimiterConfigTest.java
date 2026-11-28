package com.banking.apigateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ServerWebExchange;
import reactor.test.StepVerifier;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterConfigTest {

    private final KeyResolver keyResolver = new RateLimiterConfig().keyResolver();

    private Jwt jwtWithSubject(String subject) {
        return new Jwt("token-value", Instant.now(), Instant.now().plusSeconds(3600),
                Map.of("alg", "RS256"), Map.of("sub", subject));
    }

    @Test
    void keyResolver_resolvesToJwtSubjectWhenAuthenticated() {
        ServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/accounts").build());
        Authentication authentication = new UsernamePasswordAuthenticationToken(jwtWithSubject("user-1"), null);

        StepVerifier.create(keyResolver.resolve(exchange)
                        .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                                reactor.core.publisher.Mono.just(new SecurityContextImpl(authentication)))))
                .expectNext("user-1")
                .verifyComplete();
    }

    @Test
    void keyResolver_fallsBackToRemoteAddressWhenNoSecurityContext() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/accounts")
                .remoteAddress(new InetSocketAddress("192.168.1.5", 12345))
                .build();
        ServerWebExchange exchange = MockServerWebExchange.from(request);

        StepVerifier.create(keyResolver.resolve(exchange))
                .expectNext("192.168.1.5")
                .verifyComplete();
    }
}
