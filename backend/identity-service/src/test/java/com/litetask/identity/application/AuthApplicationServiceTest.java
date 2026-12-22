package com.litetask.identity.application;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.JwtTokenProvider;
import com.litetask.common.security.UserContextHolder;
import com.litetask.identity.domain.entity.LoginLogEntity;
import com.litetask.identity.domain.entity.PasswordResetTokenEntity;
import com.litetask.identity.domain.entity.RefreshTokenEntity;
import com.litetask.identity.domain.entity.UsersAuthEntity;
import com.litetask.identity.domain.enums.UserStatus;
import com.litetask.identity.domain.exception.IdentityErrorCode;
import com.litetask.identity.dto.request.*;
import com.litetask.identity.dto.response.AuthMeResponse;
import com.litetask.identity.dto.response.TokenResponse;
import com.litetask.identity.infrastructure.mapper.LoginLogMapper;
import com.litetask.identity.infrastructure.mapper.PasswordResetTokenMapper;
import com.litetask.identity.infrastructure.mapper.RefreshTokenMapper;
import com.litetask.identity.infrastructure.mapper.UsersAuthMapper;
import com.litetask.identity.infrastructure.mq.AuthEventPublisher;
import com.litetask.identity.infrastructure.util.HashingUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDateTime;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class AuthApplicationServiceTest {

    @Mock
    private UsersAuthMapper usersAuthMapper;
    @Mock
    private RefreshTokenMapper refreshTokenMapper;
    @Mock
    private PasswordResetTokenMapper passwordResetTokenMapper;
    @Mock
    private LoginLogMapper loginLogMapper;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private JwtTokenProvider jwtTokenProvider;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private ValueOperations<String, Object> valueOperations;
    @Mock
    private AuthEventPublisher authEventPublisher;

    @InjectMocks
    private AuthApplicationService authApplicationService;

    @BeforeAll
    public static void beforeAll() {
        MybatisConfiguration context = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(context, ""), UsersAuthEntity.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(context, ""), RefreshTokenEntity.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(context, ""), PasswordResetTokenEntity.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(context, ""), LoginLogEntity.class);
    }

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(authApplicationService, "accessTokenExpirationMs", 7200000L);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void testRegister_success() {
        RegisterRequest request = new RegisterRequest("test@example.com", "password123", "Test User");
        when(usersAuthMapper.selectOne(any())).thenReturn(null);
        when(passwordEncoder.encode("password123")).thenReturn("hashed_password");
        when(jwtTokenProvider.generateToken(any(), any(), any())).thenReturn("jwt_access_token");

        TokenResponse response = authApplicationService.register(request);

        assertNotNull(response);
        assertEquals("jwt_access_token", response.accessToken());
        assertNotNull(response.refreshToken());
        verify(usersAuthMapper, times(1)).insert(any(UsersAuthEntity.class));
        verify(refreshTokenMapper, times(1)).insert(any(RefreshTokenEntity.class));
    }

    @Test
    void testRegister_lowercasesEmailAndStoresRefreshTokenHashOnly() {
        RegisterRequest request = new RegisterRequest("Test@Example.COM", "password123", "Test User");
        when(usersAuthMapper.selectOne(any())).thenReturn(null);
        when(passwordEncoder.encode("password123")).thenReturn("hashed_password");
        when(jwtTokenProvider.generateToken(any(), eq("test@example.com"), eq("Test User"))).thenReturn("jwt_access_token");

        TokenResponse response = authApplicationService.register(request);

        ArgumentCaptor<UsersAuthEntity> userCaptor = ArgumentCaptor.forClass(UsersAuthEntity.class);
        verify(usersAuthMapper).insert(userCaptor.capture());
        assertEquals("test@example.com", userCaptor.getValue().getEmail());
        assertEquals("hashed_password", userCaptor.getValue().getPasswordHash());

        ArgumentCaptor<RefreshTokenEntity> refreshTokenCaptor = ArgumentCaptor.forClass(RefreshTokenEntity.class);
        verify(refreshTokenMapper).insert(refreshTokenCaptor.capture());
        assertNotEquals(response.refreshToken(), refreshTokenCaptor.getValue().getTokenHash());
        assertEquals(HashingUtils.sha256(response.refreshToken()), refreshTokenCaptor.getValue().getTokenHash());
    }

    @Test
    void testRegister_duplicateEmail_throwsConflict() {
        RegisterRequest request = new RegisterRequest("duplicate@example.com", "password123", "Test User");
        when(usersAuthMapper.selectOne(any())).thenReturn(new UsersAuthEntity());

        BizException exception = assertThrows(BizException.class, () -> authApplicationService.register(request));
        assertEquals(IdentityErrorCode.EMAIL_ALREADY_EXISTS.getCode(), exception.getErrorCode().getCode());
        verify(usersAuthMapper, never()).insert(any(UsersAuthEntity.class));
    }

    @Test
    void testLogin_success() {
        LoginRequest request = new LoginRequest("test@example.com", "password123");
        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(UUID.randomUUID());
        user.setEmail("test@example.com");
        user.setPasswordHash("hashed_password");
        user.setStatus(UserStatus.ACTIVE);
        user.setDisplayName("Test User");

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn(null);
        when(usersAuthMapper.selectOne(any())).thenReturn(user);
        when(passwordEncoder.matches("password123", "hashed_password")).thenReturn(true);
        when(jwtTokenProvider.generateToken(any(), any(), any())).thenReturn("jwt_access_token");

        TokenResponse response = authApplicationService.login(request, "127.0.0.1", "UserAgent");

        assertNotNull(response);
        assertEquals("jwt_access_token", response.accessToken());
        verify(redisTemplate, times(1)).delete(anyString());
        
        ArgumentCaptor<LoginLogEntity> logCaptor = ArgumentCaptor.forClass(LoginLogEntity.class);
        verify(loginLogMapper, times(1)).insert(logCaptor.capture());
        assertEquals("SUCCESS", logCaptor.getValue().getStatus());
    }

    @Test
    void testLogin_locked_throwsTooManyRequests() {
        LoginRequest request = new LoginRequest("test@example.com", "password123");
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn(5); // Locked

        BizException exception = assertThrows(BizException.class, () -> authApplicationService.login(request, "127.0.0.1", "UserAgent"));
        assertEquals(IdentityErrorCode.LOGIN_LOCKED.getCode(), exception.getErrorCode().getCode());
    }

    @Test
    void testLogin_failure_incrementsRedisCount() {
        LoginRequest request = new LoginRequest("test@example.com", "wrong_password");
        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(UUID.randomUUID());
        user.setEmail("test@example.com");
        user.setPasswordHash("hashed_password");
        user.setStatus(UserStatus.ACTIVE);

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn(2);
        when(usersAuthMapper.selectOne(any())).thenReturn(user);
        when(passwordEncoder.matches("wrong_password", "hashed_password")).thenReturn(false);

        BizException exception = assertThrows(BizException.class, () -> authApplicationService.login(request, "127.0.0.1", "UserAgent"));
        assertEquals(IdentityErrorCode.INVALID_CREDENTIALS.getCode(), exception.getErrorCode().getCode());

        verify(valueOperations, times(1)).set(anyString(), eq(3), any(java.time.Duration.class));
        
        ArgumentCaptor<LoginLogEntity> logCaptor = ArgumentCaptor.forClass(LoginLogEntity.class);
        verify(loginLogMapper, times(1)).insert(logCaptor.capture());
        assertEquals("FAILURE", logCaptor.getValue().getStatus());
    }

    @Test
    void testRefresh_success() {
        RefreshTokenRequest request = new RefreshTokenRequest("raw_refresh_token");
        String hash = HashingUtils.sha256("raw_refresh_token");
        RefreshTokenEntity oldToken = new RefreshTokenEntity();
        oldToken.setId(UUID.randomUUID());
        oldToken.setUserId(UUID.randomUUID());
        oldToken.setTokenHash(hash);
        oldToken.setRevoked(false);
        oldToken.setExpiresAt(LocalDateTime.now().plusDays(1));

        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(oldToken.getUserId());
        user.setEmail("test@example.com");
        user.setStatus(UserStatus.ACTIVE);

        when(refreshTokenMapper.selectOne(any())).thenReturn(oldToken);
        when(refreshTokenMapper.update(any(), any())).thenReturn(1);
        when(usersAuthMapper.selectById(oldToken.getUserId())).thenReturn(user);
        when(jwtTokenProvider.generateToken(any(), any(), any())).thenReturn("new_access_token");

        TokenResponse response = authApplicationService.refresh(request);

        assertNotNull(response);
        assertEquals("new_access_token", response.accessToken());
        verify(refreshTokenMapper, times(1)).update(any(), any());
        verify(refreshTokenMapper, times(1)).insert(any(RefreshTokenEntity.class));
    }

    @Test
    void testRefresh_tokenConsumedConcurrently_throwsInvalidRefreshToken() {
        RefreshTokenRequest request = new RefreshTokenRequest("raw_refresh_token");
        RefreshTokenEntity token = new RefreshTokenEntity();
        token.setId(UUID.randomUUID());
        token.setUserId(UUID.randomUUID());
        token.setRevoked(false);
        token.setExpiresAt(LocalDateTime.now().plusDays(1));

        when(refreshTokenMapper.selectOne(any())).thenReturn(token);
        when(refreshTokenMapper.update(any(), any())).thenReturn(0);

        BizException exception = assertThrows(BizException.class, () -> authApplicationService.refresh(request));
        assertEquals(IdentityErrorCode.INVALID_REFRESH_TOKEN.getCode(), exception.getErrorCode().getCode());
        verify(usersAuthMapper, never()).selectById(any());
        verify(refreshTokenMapper, never()).insert(any(RefreshTokenEntity.class));
    }

    @Test
    void testRefresh_revokedToken_throwsInvalidRefreshToken() {
        RefreshTokenRequest request = new RefreshTokenRequest("raw_refresh_token");
        RefreshTokenEntity revokedToken = new RefreshTokenEntity();
        revokedToken.setRevoked(true);
        revokedToken.setExpiresAt(LocalDateTime.now().plusDays(1));

        when(refreshTokenMapper.selectOne(any())).thenReturn(revokedToken);

        BizException exception = assertThrows(BizException.class, () -> authApplicationService.refresh(request));
        assertEquals(IdentityErrorCode.INVALID_REFRESH_TOKEN.getCode(), exception.getErrorCode().getCode());
        verify(refreshTokenMapper, never()).updateById(any(RefreshTokenEntity.class));
        verify(refreshTokenMapper, never()).insert(any(RefreshTokenEntity.class));
        verify(usersAuthMapper, never()).selectById(any());
    }

    @Test
    void testLogout_revokesToken() {
        LogoutRequest request = new LogoutRequest("raw_refresh_token");
        RefreshTokenEntity token = new RefreshTokenEntity();
        token.setRevoked(false);

        when(refreshTokenMapper.selectOne(any())).thenReturn(token);

        authApplicationService.logout(request);

        assertTrue(token.getRevoked());
        verify(refreshTokenMapper, times(1)).updateById(token);
    }

    @Test
    void testGetMe_success() {
        UUID userId = UUID.randomUUID();
        CurrentUser currentUser = new CurrentUser(userId, "test@example.com", "Test");
        UserContextHolder.set(currentUser);

        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(userId);
        user.setEmail("test@example.com");
        user.setDisplayName("Test");
        user.setStatus(UserStatus.ACTIVE);

        when(usersAuthMapper.selectById(userId)).thenReturn(user);

        AuthMeResponse response = authApplicationService.getMe();

        assertNotNull(response);
        assertEquals(userId, response.userId());
        assertEquals("test@example.com", response.email());
        assertEquals("ACTIVE", response.status());
    }

    @Test
    void testChangePassword_success() {
        UUID userId = UUID.randomUUID();
        CurrentUser currentUser = new CurrentUser(userId, "test@example.com", "Test");
        UserContextHolder.set(currentUser);

        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(userId);
        user.setPasswordHash("old_hashed_password");

        when(usersAuthMapper.selectById(userId)).thenReturn(user);
        when(passwordEncoder.matches("old_password", "old_hashed_password")).thenReturn(true);
        when(passwordEncoder.encode("new_password")).thenReturn("new_hashed_password");

        ChangePasswordRequest request = new ChangePasswordRequest("old_password", "new_password");
        authApplicationService.changePassword(request);

        assertEquals("new_hashed_password", user.getPasswordHash());
        verify(usersAuthMapper, times(1)).updateById(user);
        verify(refreshTokenMapper, times(1)).update(any(), any());
    }

    @Test
    void testForgotPassword_publishesEvent() {
        ForgotPasswordRequest request = new ForgotPasswordRequest("test@example.com");
        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(UUID.randomUUID());
        user.setEmail("test@example.com");

        when(usersAuthMapper.selectOne(any())).thenReturn(user);

        authApplicationService.forgotPassword(request);

        verify(passwordResetTokenMapper, times(1)).insert(any(PasswordResetTokenEntity.class));
        verify(authEventPublisher, times(1)).publishPasswordReset(eq("test@example.com"), anyString(), any());
    }

    @Test
    void testForgotPassword_unknownEmail_doesNotCreateTokenOrPublishEvent() {
        ForgotPasswordRequest request = new ForgotPasswordRequest("missing@example.com");
        when(usersAuthMapper.selectOne(any())).thenReturn(null);

        authApplicationService.forgotPassword(request);

        verify(passwordResetTokenMapper, never()).insert(any(PasswordResetTokenEntity.class));
        verify(authEventPublisher, never()).publishPasswordReset(anyString(), anyString(), any());
    }

    @Test
    void testResetPassword_success() {
        ResetPasswordRequest request = new ResetPasswordRequest("reset_token", "new_password");
        PasswordResetTokenEntity tokenEntity = new PasswordResetTokenEntity();
        tokenEntity.setId(UUID.randomUUID());
        tokenEntity.setUserId(UUID.randomUUID());
        tokenEntity.setToken("reset_token");
        tokenEntity.setUsed(false);
        tokenEntity.setExpiresAt(LocalDateTime.now().plusHours(1));

        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(tokenEntity.getUserId());
        user.setPasswordHash("old_hashed_password");

        when(passwordResetTokenMapper.selectOne(any())).thenReturn(tokenEntity);
        when(passwordResetTokenMapper.update(any(), any())).thenReturn(1);
        when(usersAuthMapper.selectById(tokenEntity.getUserId())).thenReturn(user);
        when(passwordEncoder.encode("new_password")).thenReturn("new_hashed_password");

        authApplicationService.resetPassword(request);

        assertEquals("new_hashed_password", user.getPasswordHash());
        verify(passwordResetTokenMapper, times(1)).update(any(), any());
        verify(usersAuthMapper, times(1)).updateById(user);
        verify(refreshTokenMapper, times(1)).update(any(), any());
    }

    @Test
    void testResetPassword_tokenConsumedConcurrently_throwsInvalidOrExpiredResetToken() {
        ResetPasswordRequest request = new ResetPasswordRequest("reset_token", "new_password");
        PasswordResetTokenEntity tokenEntity = new PasswordResetTokenEntity();
        tokenEntity.setId(UUID.randomUUID());
        tokenEntity.setUserId(UUID.randomUUID());
        tokenEntity.setUsed(false);
        tokenEntity.setExpiresAt(LocalDateTime.now().plusHours(1));

        when(passwordResetTokenMapper.selectOne(any())).thenReturn(tokenEntity);
        when(passwordResetTokenMapper.update(any(), any())).thenReturn(0);

        BizException exception = assertThrows(BizException.class, () -> authApplicationService.resetPassword(request));
        assertEquals(IdentityErrorCode.INVALID_OR_EXPIRED_RESET_TOKEN.getCode(), exception.getErrorCode().getCode());
        verify(usersAuthMapper, never()).selectById(any());
        verify(usersAuthMapper, never()).updateById(any(UsersAuthEntity.class));
        verify(refreshTokenMapper, never()).update(any(), any());
    }

    @Test
    void testResetPassword_usedToken_throwsInvalidOrExpiredResetToken() {
        ResetPasswordRequest request = new ResetPasswordRequest("used_token", "new_password");
        when(passwordResetTokenMapper.selectOne(any())).thenReturn(null);

        BizException exception = assertThrows(BizException.class, () -> authApplicationService.resetPassword(request));
        assertEquals(IdentityErrorCode.INVALID_OR_EXPIRED_RESET_TOKEN.getCode(), exception.getErrorCode().getCode());
        verify(passwordResetTokenMapper, never()).updateById(any(PasswordResetTokenEntity.class));
        verify(usersAuthMapper, never()).updateById(any(UsersAuthEntity.class));
        verify(refreshTokenMapper, never()).update(any(), any());
    }
}
