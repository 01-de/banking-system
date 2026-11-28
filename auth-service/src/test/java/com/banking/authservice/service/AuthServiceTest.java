package com.banking.authservice.service;

import com.banking.authservice.dto.AuthResponse;
import com.banking.authservice.dto.LoginRequest;
import com.banking.authservice.dto.RegisterRequest;
import com.banking.authservice.entity.User;
import com.banking.authservice.entity.UserRole;
import com.banking.authservice.repository.UserRepository;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtService jwtService;

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private AuthService authService;

    private User user;

    @BeforeEach
    void setUp() {
        user = new User();
        user.setId("user-1");
        user.setEmail("john@example.com");
        user.setPhone("+1234567890");
        user.setPasswordHash("hashed-password");
        user.setRole(UserRole.CUSTOMER);
        user.setEnabled(true);
        user.setAccountLocked(false);
    }

    // --- register ---

    @Test
    void register_savesEncodedPasswordAsActiveCustomer() {
        RegisterRequest request = new RegisterRequest();
        request.setEmail("jane@example.com");
        request.setPhone("+1987654321");
        request.setPassword("password123");

        when(userRepository.existsByEmail("jane@example.com")).thenReturn(false);
        when(passwordEncoder.encode("password123")).thenReturn("encoded-password");

        authService.register(request);

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(captor.capture());
        User saved = captor.getValue();
        assertThat(saved.getEmail()).isEqualTo("jane@example.com");
        assertThat(saved.getPasswordHash()).isEqualTo("encoded-password");
        assertThat(saved.getRole()).isEqualTo(UserRole.CUSTOMER);
        assertThat(saved.isEnabled()).isTrue();
        assertThat(saved.isAccountLocked()).isFalse();
    }

    @Test
    void register_throwsWhenEmailAlreadyRegistered() {
        RegisterRequest request = new RegisterRequest();
        request.setEmail("john@example.com");

        when(userRepository.existsByEmail("john@example.com")).thenReturn(true);

        assertThatThrownBy(() -> authService.register(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already exists");

        verify(userRepository, never()).save(any());
    }

    // --- login ---

    @Test
    void login_returnsTokenPairForValidCredentials() {
        LoginRequest request = new LoginRequest();
        request.setEmail("john@example.com");
        request.setPassword("password123");

        when(userRepository.findByEmail("john@example.com")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password123", "hashed-password")).thenReturn(true);
        when(jwtService.issueAccessToken("user-1", "john@example.com", UserRole.CUSTOMER)).thenReturn("access-token");
        when(jwtService.issueRefreshToken("user-1"))
                .thenReturn(new JwtService.IssuedRefreshToken("refresh-token", "jti-1", Duration.ofDays(7)));
        when(jwtService.accessTokenTtlSeconds()).thenReturn(900L);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        AuthResponse response = authService.login(request);

        assertThat(response.getAccessToken()).isEqualTo("access-token");
        assertThat(response.getRefreshToken()).isEqualTo("refresh-token");
        assertThat(response.getExpiresIn()).isEqualTo(900L);
        assertThat(response.getRole()).isEqualTo("CUSTOMER");

        verify(valueOperations).set(eq("refresh:jti-1"), eq("user-1"), eq(Duration.ofDays(7).toSeconds()), eq(TimeUnit.SECONDS));
    }

    @Test
    void login_throwsWhenUserNotFound() {
        LoginRequest request = new LoginRequest();
        request.setEmail("missing@example.com");
        request.setPassword("password123");

        when(userRepository.findByEmail("missing@example.com")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.login(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid email or password");
    }

    @Test
    void login_throwsWhenPasswordDoesNotMatch() {
        LoginRequest request = new LoginRequest();
        request.setEmail("john@example.com");
        request.setPassword("wrong-password");

        when(userRepository.findByEmail("john@example.com")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrong-password", "hashed-password")).thenReturn(false);

        assertThatThrownBy(() -> authService.login(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid email or password");
    }

    @Test
    void login_throwsWhenAccountDisabled() {
        user.setEnabled(false);
        LoginRequest request = new LoginRequest();
        request.setEmail("john@example.com");
        request.setPassword("password123");

        when(userRepository.findByEmail("john@example.com")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password123", "hashed-password")).thenReturn(true);

        assertThatThrownBy(() -> authService.login(request))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disabled");
    }

    @Test
    void login_throwsWhenAccountLocked() {
        user.setAccountLocked(true);
        LoginRequest request = new LoginRequest();
        request.setEmail("john@example.com");
        request.setPassword("password123");

        when(userRepository.findByEmail("john@example.com")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("password123", "hashed-password")).thenReturn(true);

        assertThatThrownBy(() -> authService.login(request))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("locked");
    }

    // --- refresh ---

    @Test
    void refresh_issuesNewTokenPairAndRevokesOldRefreshToken() {
        Claims claims = org.mockito.Mockito.mock(Claims.class);
        when(claims.getId()).thenReturn("jti-old");
        when(claims.getSubject()).thenReturn("user-1");
        when(jwtService.parseAndValidate("old-refresh-token")).thenReturn(claims);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("refresh:jti-old")).thenReturn("user-1");
        when(userRepository.findById("user-1")).thenReturn(Optional.of(user));
        when(jwtService.issueAccessToken(anyString(), anyString(), any())).thenReturn("new-access-token");
        when(jwtService.issueRefreshToken("user-1"))
                .thenReturn(new JwtService.IssuedRefreshToken("new-refresh-token", "jti-new", Duration.ofDays(7)));
        when(jwtService.accessTokenTtlSeconds()).thenReturn(900L);

        AuthResponse response = authService.refresh("old-refresh-token");

        assertThat(response.getAccessToken()).isEqualTo("new-access-token");
        assertThat(response.getRefreshToken()).isEqualTo("new-refresh-token");
        verify(redisTemplate).delete("refresh:jti-old");
        verify(valueOperations).set(eq("refresh:jti-new"), eq("user-1"), anyLong(), eq(TimeUnit.SECONDS));
    }

    @Test
    void refresh_throwsWhenTokenNotFoundInRedis() {
        Claims claims = org.mockito.Mockito.mock(Claims.class);
        when(claims.getId()).thenReturn("jti-old");
        when(claims.getSubject()).thenReturn("user-1");
        when(jwtService.parseAndValidate("old-refresh-token")).thenReturn(claims);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("refresh:jti-old")).thenReturn(null);

        assertThatThrownBy(() -> authService.refresh("old-refresh-token"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid or has been revoked");
    }

    @Test
    void refresh_throwsWhenStoredUserIdDoesNotMatch() {
        Claims claims = org.mockito.Mockito.mock(Claims.class);
        when(claims.getId()).thenReturn("jti-old");
        when(claims.getSubject()).thenReturn("user-1");
        when(jwtService.parseAndValidate("old-refresh-token")).thenReturn(claims);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("refresh:jti-old")).thenReturn("someone-else");

        assertThatThrownBy(() -> authService.refresh("old-refresh-token"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid or has been revoked");
    }

    // --- logout ---

    @Test
    void logout_deletesRefreshTokenFromRedis() {
        Claims claims = org.mockito.Mockito.mock(Claims.class);
        when(claims.getId()).thenReturn("jti-1");
        when(jwtService.parseAndValidate("refresh-token")).thenReturn(claims);

        authService.logout("refresh-token");

        verify(redisTemplate).delete("refresh:jti-1");
    }
}
