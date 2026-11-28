package com.banking.authcommon.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RoleJwtAuthenticationConverterTest {

    private final RoleJwtAuthenticationConverter converter = new RoleJwtAuthenticationConverter();

    private Jwt jwtWithClaims(Map<String, Object> claims) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claims(c -> c.putAll(claims))
                .subject((String) claims.getOrDefault("sub", "user-1"))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
    }

    @Test
    void convert_mapsRoleClaimToPrefixedGrantedAuthority() {
        Jwt jwt = jwtWithClaims(Map.of("sub", "user-1", "role", "CUSTOMER"));

        AbstractAuthenticationToken token = converter.convert(jwt);

        assertThat(token.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_CUSTOMER");
        assertThat(token.getName()).isEqualTo("user-1");
    }

    @Test
    void convert_returnsNoAuthoritiesWhenRoleClaimMissing() {
        Jwt jwt = jwtWithClaims(Map.of("sub", "user-1"));

        AbstractAuthenticationToken token = converter.convert(jwt);

        assertThat(token.getAuthorities()).isEmpty();
    }

    @Test
    void convert_returnsNoAuthoritiesWhenRoleClaimBlank() {
        Jwt jwt = jwtWithClaims(Map.of("sub", "user-1", "role", "   "));

        AbstractAuthenticationToken token = converter.convert(jwt);

        assertThat(token.getAuthorities()).isEmpty();
    }
}
