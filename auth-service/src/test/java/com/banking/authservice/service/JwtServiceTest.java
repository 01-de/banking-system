package com.banking.authservice.service;

import com.banking.authservice.entity.UserRole;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.SignatureException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private JwtService jwtService;
    private PrivateKey privateKey;
    private PublicKey publicKey;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        privateKey = keyPair.getPrivate();
        publicKey = keyPair.getPublic();

        jwtService = new JwtService(privateKey, publicKey);
        ReflectionTestUtils.setField(jwtService, "accessTokenTtlMinutes", 15L);
        ReflectionTestUtils.setField(jwtService, "refreshTokenTtlDays", 7L);
        ReflectionTestUtils.setField(jwtService, "serviceTokenTtlMinutes", 2L);
    }

    @Test
    void issueAccessToken_producesTokenWithExpectedClaims() {
        String token = jwtService.issueAccessToken("user-1", "john@example.com", UserRole.CUSTOMER);

        Claims claims = jwtService.parseAndValidate(token);

        assertThat(claims.getSubject()).isEqualTo("user-1");
        assertThat(claims.get("email")).isEqualTo("john@example.com");
        assertThat(claims.get("role")).isEqualTo("CUSTOMER");
        assertThat(claims.getId()).isNotBlank();
        assertThat(claims.getExpiration()).isAfter(claims.getIssuedAt());
    }

    @Test
    void issueRefreshToken_producesTokenWithMatchingJtiAndTtl() {
        JwtService.IssuedRefreshToken issued = jwtService.issueRefreshToken("user-1");

        Claims claims = jwtService.parseAndValidate(issued.token());

        assertThat(claims.getSubject()).isEqualTo("user-1");
        assertThat(claims.getId()).isEqualTo(issued.jti());
        assertThat(issued.ttl()).isEqualTo(Duration.ofDays(7));
    }

    @Test
    void issueServiceToken_producesTokenWithServiceRole() {
        String token = jwtService.issueServiceToken("payment-service");

        Claims claims = jwtService.parseAndValidate(token);

        assertThat(claims.getSubject()).isEqualTo("payment-service");
        assertThat(claims.get("role")).isEqualTo("SERVICE");
    }

    @Test
    void accessTokenTtlSeconds_convertsMinutesToSeconds() {
        assertThat(jwtService.accessTokenTtlSeconds()).isEqualTo(15 * 60);
    }

    @Test
    void serviceTokenTtlSeconds_convertsMinutesToSeconds() {
        assertThat(jwtService.serviceTokenTtlSeconds()).isEqualTo(2 * 60);
    }

    @Test
    void parseAndValidate_throwsWhenTokenSignedByDifferentKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        PrivateKey otherPrivateKey = generator.generateKeyPair().getPrivate();

        String tokenSignedByOtherKey = Jwts.builder()
                .subject("user-1")
                .signWith(otherPrivateKey, Jwts.SIG.RS256)
                .compact();

        assertThatThrownBy(() -> jwtService.parseAndValidate(tokenSignedByOtherKey))
                .isInstanceOf(SignatureException.class);
    }

    @Test
    void parseAndValidate_throwsWhenTokenExpired() {
        Instant past = Instant.now().minus(Duration.ofHours(1));
        String expiredToken = Jwts.builder()
                .subject("user-1")
                .issuedAt(Date.from(past.minusSeconds(60)))
                .expiration(Date.from(past))
                .signWith(privateKey, Jwts.SIG.RS256)
                .compact();

        assertThatThrownBy(() -> jwtService.parseAndValidate(expiredToken))
                .isInstanceOf(ExpiredJwtException.class);
    }
}
