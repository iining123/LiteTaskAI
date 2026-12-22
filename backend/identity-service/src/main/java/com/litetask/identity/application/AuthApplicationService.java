package com.litetask.identity.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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
import com.litetask.common.redis.RedisKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Application service orchestrating the identity workflows behind {@link AuthController}:
 * registration, login, token refresh, logout, current-profile lookup, and password
 * change/forgot/reset.
 *
 * <p>Passwords are only ever stored as {@link PasswordEncoder} hashes and are verified on login
 * and password change; plain-text passwords never leave the request DTO. Login failures are
 * counted per email in Redis and the email is temporarily locked for
 * {@link #LOGIN_LOCK_MINUTES} minutes after {@link #MAX_LOGIN_FAILURES} consecutive failures.
 * Every login attempt is additionally written to the {@link LoginLogEntity} audit table.
 *
 * <p>Refresh tokens are stored as SHA-256 hashes (see {@link HashingUtils}) in the
 * {@code refresh_tokens} table, expire after {@link #REFRESH_TOKEN_EXPIRATION_DAYS} days, and
 * are rotated on every use: the presented token is atomically revoked before a new pair is
 * issued, so a replayed token is rejected. Logout and password change also revoke the user's
 * refresh tokens. Forgot-password tokens are single-use, expire after one hour, and the reset
 * request is published to RabbitMQ via {@link AuthEventPublisher}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthApplicationService {

    private final UsersAuthMapper usersAuthMapper;
    private final RefreshTokenMapper refreshTokenMapper;
    private final PasswordResetTokenMapper passwordResetTokenMapper;
    private final LoginLogMapper loginLogMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final RedisTemplate<String, Object> redisTemplate;
    private final AuthEventPublisher authEventPublisher;

    @Value("${litetask.jwt.expiration-ms:7200000}")
    private long accessTokenExpirationMs;

    private static final long REFRESH_TOKEN_EXPIRATION_DAYS = 14;
    private static final int MAX_LOGIN_FAILURES = 5;
    private static final int LOGIN_LOCK_MINUTES = 15;

    /**
     * Registers a new {@link UserStatus#ACTIVE} user and returns a token pair for immediate login.
     *
     * @param request email (normalised to lower case), raw password and display name
     * @return a fresh access/refresh token pair
     * @throws BizException with {@link IdentityErrorCode#EMAIL_ALREADY_EXISTS} if the email is taken
     */
    @Transactional
    public TokenResponse register(RegisterRequest request) {
        String emailLower = request.email().toLowerCase();
        
        // 1. Check duplicate email
        UsersAuthEntity existing = usersAuthMapper.selectOne(
            new LambdaQueryWrapper<UsersAuthEntity>().eq(UsersAuthEntity::getEmail, emailLower)
        );
        if (existing != null) {
            throw new BizException(IdentityErrorCode.EMAIL_ALREADY_EXISTS);
        }

        // 2. Create User
        UsersAuthEntity user = new UsersAuthEntity();
        user.setId(UUID.randomUUID());
        user.setEmail(emailLower);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setDisplayName(request.displayName());
        user.setStatus(UserStatus.ACTIVE);
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        usersAuthMapper.insert(user);

        // 3. Generate tokens
        return generateTokensForUser(user);
    }

    /**
     * Authenticates a user and returns a token pair. A successful attempt clears the Redis
     * failure counter; a failed attempt increments it and is recorded in the login audit log.
     *
     * @param request   credentials to validate
     * @param ipAddress client IP recorded in the login audit log
     * @param userAgent client User-Agent recorded in the login audit log
     * @return a fresh access/refresh token pair
     * @throws BizException with {@link IdentityErrorCode#LOGIN_LOCKED} when the account is
     *                      temporarily locked, {@link IdentityErrorCode#USER_DISABLED} for a
     *                      non-active account, or {@link IdentityErrorCode#INVALID_CREDENTIALS}
     *                      for an unknown email or wrong password
     */
    @Transactional
    public TokenResponse login(LoginRequest request, String ipAddress, String userAgent) {
        String emailLower = request.email().toLowerCase();
        String redisKey = RedisKeys.buildKey("auth", "login", "fail", emailLower);

        // 1. Check failed count lock
        Integer failCount = (Integer) redisTemplate.opsForValue().get(redisKey);
        if (failCount != null && failCount >= MAX_LOGIN_FAILURES) {
            log.warn("Login locked for email: {}", emailLower);
            throw new BizException(IdentityErrorCode.LOGIN_LOCKED);
        }

        // 2. Find user
        UsersAuthEntity user = usersAuthMapper.selectOne(
            new LambdaQueryWrapper<UsersAuthEntity>().eq(UsersAuthEntity::getEmail, emailLower)
        );

        if (user == null) {
            recordLoginFailure(emailLower, ipAddress, userAgent, "User not found", redisKey, failCount);
            throw new BizException(IdentityErrorCode.INVALID_CREDENTIALS);
        }

        if (user.getStatus() != UserStatus.ACTIVE) {
            recordLoginFailure(emailLower, ipAddress, userAgent, "User disabled", redisKey, failCount);
            throw new BizException(IdentityErrorCode.USER_DISABLED);
        }

        // 3. Match password
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            recordLoginFailure(emailLower, ipAddress, userAgent, "Password incorrect", redisKey, failCount);
            throw new BizException(IdentityErrorCode.INVALID_CREDENTIALS);
        }

        // 4. Success logic
        redisTemplate.delete(redisKey);
        recordLoginSuccess(emailLower, ipAddress, userAgent);

        return generateTokensForUser(user);
    }

    /**
     * Rotates a refresh token into a new token pair. The presented token must exist, be unrevoked
     * and unexpired; it is revoked atomically as part of the rotation so it cannot be replayed.
     *
     * @param request the refresh token to validate and rotate
     * @return a fresh access/refresh token pair
     * @throws BizException with {@link IdentityErrorCode#INVALID_REFRESH_TOKEN} when the token is
     *                      unknown, revoked or expired, {@link IdentityErrorCode#USER_NOT_FOUND}
     *                      when the owning user no longer exists, or
     *                      {@link IdentityErrorCode#USER_DISABLED} for a non-active account
     */
    @Transactional
    public TokenResponse refresh(RefreshTokenRequest request) {
        String rawToken = request.refreshToken();
        String tokenHash = HashingUtils.sha256(rawToken);

        // 1. Find the refresh token
        RefreshTokenEntity tokenEntity = refreshTokenMapper.selectOne(
            new LambdaQueryWrapper<RefreshTokenEntity>().eq(RefreshTokenEntity::getTokenHash, tokenHash)
        );

        if (tokenEntity == null || tokenEntity.getRevoked() || tokenEntity.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BizException(IdentityErrorCode.INVALID_REFRESH_TOKEN);
        }

        // 2. Mark old token as revoked (rotation)
        int revoked = refreshTokenMapper.update(null,
            new LambdaUpdateWrapper<RefreshTokenEntity>()
                .eq(RefreshTokenEntity::getId, tokenEntity.getId())
                .eq(RefreshTokenEntity::getRevoked, false)
                .set(RefreshTokenEntity::getRevoked, true)
                .set(RefreshTokenEntity::getUpdatedAt, LocalDateTime.now())
        );
        if (revoked != 1) {
            throw new BizException(IdentityErrorCode.INVALID_REFRESH_TOKEN);
        }

        // 3. Fetch user
        UsersAuthEntity user = usersAuthMapper.selectById(tokenEntity.getUserId());
        if (user == null) {
            throw new BizException(IdentityErrorCode.USER_NOT_FOUND);
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new BizException(IdentityErrorCode.USER_DISABLED);
        }

        // 4. Generate new tokens
        return generateTokensForUser(user);
    }

    /**
     * Revokes the presented refresh token if it is still active. Idempotent: an unknown or
     * already-revoked token is silently ignored.
     *
     * @param request the refresh token to revoke
     */
    @Transactional
    public void logout(LogoutRequest request) {
        String tokenHash = HashingUtils.sha256(request.refreshToken());
        RefreshTokenEntity tokenEntity = refreshTokenMapper.selectOne(
            new LambdaQueryWrapper<RefreshTokenEntity>().eq(RefreshTokenEntity::getTokenHash, tokenHash)
        );
        if (tokenEntity != null && !tokenEntity.getRevoked()) {
            tokenEntity.setRevoked(true);
            tokenEntity.setUpdatedAt(LocalDateTime.now());
            refreshTokenMapper.updateById(tokenEntity);
        }
    }

    /**
     * Returns the identity profile of the authenticated caller from the security context.
     *
     * @return the caller's profile
     * @throws BizException with {@link IdentityErrorCode#UNAUTHORIZED} when no caller is present
     *                      in the context, or {@link IdentityErrorCode#USER_NOT_FOUND} when the
     *                      user no longer exists
     */
    public AuthMeResponse getMe() {
        CurrentUser currentUser = UserContextHolder.get();
        if (currentUser == null || currentUser.getUserId() == null) {
            throw new BizException(IdentityErrorCode.UNAUTHORIZED);
        }

        UsersAuthEntity user = usersAuthMapper.selectById(currentUser.getUserId());
        if (user == null) {
            throw new BizException(IdentityErrorCode.USER_NOT_FOUND);
        }

        return new AuthMeResponse(
            user.getId(),
            user.getEmail(),
            user.getDisplayName(),
            user.getStatus().name(),
            user.getAvatarFileId(),
            user.getTimezone(),
            user.getLocale()
        );
    }

    /**
     * Verifies the current password, stores the new one, and revokes all of the user's refresh
     * tokens so other sessions are logged out.
     *
     * @param request old and new password
     * @throws BizException with {@link IdentityErrorCode#UNAUTHORIZED} when no caller is present,
     *                      {@link IdentityErrorCode#USER_NOT_FOUND} when the user no longer
     *                      exists, or {@link IdentityErrorCode#INVALID_CREDENTIALS} when the old
     *                      password does not match
     */
    @Transactional
    public void changePassword(ChangePasswordRequest request) {
        CurrentUser currentUser = UserContextHolder.get();
        if (currentUser == null || currentUser.getUserId() == null) {
            throw new BizException(IdentityErrorCode.UNAUTHORIZED);
        }

        UsersAuthEntity user = usersAuthMapper.selectById(currentUser.getUserId());
        if (user == null) {
            throw new BizException(IdentityErrorCode.USER_NOT_FOUND);
        }

        // 1. Verify old password
        if (!passwordEncoder.matches(request.oldPassword(), user.getPasswordHash())) {
            throw new BizException(IdentityErrorCode.INVALID_CREDENTIALS);
        }

        // 2. Save new password
        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        user.setUpdatedAt(LocalDateTime.now());
        usersAuthMapper.updateById(user);

        // 3. Revoke all refresh tokens
        revokeAllUserRefreshTokens(user.getId());
    }

    /**
     * Creates a single-use, one-hour password reset token and publishes a
     * {@code email.password.reset} event to RabbitMQ. Always returns successfully for unknown
     * emails to avoid leaking which addresses are registered.
     *
     * @param request the email to issue a reset token for
     */
    @Transactional
    public void forgotPassword(ForgotPasswordRequest request) {
        String emailLower = request.email().toLowerCase();

        // 1. Find user
        UsersAuthEntity user = usersAuthMapper.selectOne(
            new LambdaQueryWrapper<UsersAuthEntity>().eq(UsersAuthEntity::getEmail, emailLower)
        );

        // Always return success to prevent user email enumeration.
        if (user == null) {
            log.info("Forgot password requested for non-existent email: {}", emailLower);
            return;
        }

        // 2. Generate reset token
        String resetToken = UUID.randomUUID().toString().replace("-", "");
        PasswordResetTokenEntity tokenEntity = new PasswordResetTokenEntity();
        tokenEntity.setId(UUID.randomUUID());
        tokenEntity.setUserId(user.getId());
        tokenEntity.setToken(resetToken);
        tokenEntity.setUsed(false);
        tokenEntity.setExpiresAt(LocalDateTime.now().plusHours(1)); // Valid for 1 hour
        tokenEntity.setCreatedAt(LocalDateTime.now());
        tokenEntity.setUpdatedAt(LocalDateTime.now());
        passwordResetTokenMapper.insert(tokenEntity);

        // 3. Publish email reset event
        authEventPublisher.publishPasswordReset(emailLower, resetToken, tokenEntity.getExpiresAt());
    }

    /**
     * Consumes a valid reset token and replaces the user's password, revoking all of their
     * refresh tokens afterwards. A token can only be used once.
     *
     * @param request the reset token and the new password
     * @throws BizException with {@link IdentityErrorCode#INVALID_OR_EXPIRED_RESET_TOKEN} when the
     *                      token is unknown, already used or expired, or
     *                      {@link IdentityErrorCode#USER_NOT_FOUND} when the owning user no
     *                      longer exists
     */
    @Transactional
    public void resetPassword(ResetPasswordRequest request) {
        // 1. Find the reset token
        PasswordResetTokenEntity tokenEntity = passwordResetTokenMapper.selectOne(
            new LambdaQueryWrapper<PasswordResetTokenEntity>()
                .eq(PasswordResetTokenEntity::getToken, request.resetToken())
                .eq(PasswordResetTokenEntity::getUsed, false)
        );

        if (tokenEntity == null || tokenEntity.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BizException(IdentityErrorCode.INVALID_OR_EXPIRED_RESET_TOKEN);
        }

        // 2. Mark reset token as used
        int used = passwordResetTokenMapper.update(null,
            new LambdaUpdateWrapper<PasswordResetTokenEntity>()
                .eq(PasswordResetTokenEntity::getId, tokenEntity.getId())
                .eq(PasswordResetTokenEntity::getUsed, false)
                .set(PasswordResetTokenEntity::getUsed, true)
                .set(PasswordResetTokenEntity::getUpdatedAt, LocalDateTime.now())
        );
        if (used != 1) {
            throw new BizException(IdentityErrorCode.INVALID_OR_EXPIRED_RESET_TOKEN);
        }

        // 3. Update password
        UsersAuthEntity user = usersAuthMapper.selectById(tokenEntity.getUserId());
        if (user == null) {
            throw new BizException(IdentityErrorCode.USER_NOT_FOUND);
        }

        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        user.setUpdatedAt(LocalDateTime.now());
        usersAuthMapper.updateById(user);

        // 4. Revoke all active refresh tokens for the user
        revokeAllUserRefreshTokens(user.getId());
    }

    private TokenResponse generateTokensForUser(UsersAuthEntity user) {
        // Generate JWT
        String accessToken = jwtTokenProvider.generateToken(user.getId(), user.getEmail(), user.getDisplayName());
        long expiresIn = accessTokenExpirationMs / 1000;

        // Generate Refresh Token
        String rawRefreshToken = UUID.randomUUID().toString().replace("-", "");
        String tokenHash = HashingUtils.sha256(rawRefreshToken);

        RefreshTokenEntity refreshTokenEntity = new RefreshTokenEntity();
        refreshTokenEntity.setId(UUID.randomUUID());
        refreshTokenEntity.setUserId(user.getId());
        refreshTokenEntity.setTokenHash(tokenHash);
        refreshTokenEntity.setRevoked(false);
        refreshTokenEntity.setExpiresAt(LocalDateTime.now().plusDays(REFRESH_TOKEN_EXPIRATION_DAYS));
        refreshTokenEntity.setCreatedAt(LocalDateTime.now());
        refreshTokenEntity.setUpdatedAt(LocalDateTime.now());
        refreshTokenMapper.insert(refreshTokenEntity);

        return new TokenResponse(accessToken, rawRefreshToken, expiresIn);
    }

    private void revokeAllUserRefreshTokens(UUID userId) {
        refreshTokenMapper.update(null,
            new LambdaUpdateWrapper<RefreshTokenEntity>()
                .eq(RefreshTokenEntity::getUserId, userId)
                .set(RefreshTokenEntity::getRevoked, true)
                .set(RefreshTokenEntity::getUpdatedAt, LocalDateTime.now())
        );
    }

    private void recordLoginSuccess(String email, String ip, String ua) {
        LoginLogEntity logEntity = new LoginLogEntity();
        logEntity.setId(UUID.randomUUID());
        logEntity.setEmail(email);
        logEntity.setIpAddress(ip);
        logEntity.setUserAgent(ua);
        logEntity.setStatus("SUCCESS");
        logEntity.setCreatedAt(LocalDateTime.now());
        loginLogMapper.insert(logEntity);
    }

    private void recordLoginFailure(String email, String ip, String ua, String reason, String redisKey, Integer currentCount) {
        // Increment fail count in redis
        int newCount = currentCount == null ? 1 : currentCount + 1;
        redisTemplate.opsForValue().set(redisKey, newCount, Duration.ofMinutes(LOGIN_LOCK_MINUTES));

        LoginLogEntity logEntity = new LoginLogEntity();
        logEntity.setId(UUID.randomUUID());
        logEntity.setEmail(email);
        logEntity.setIpAddress(ip);
        logEntity.setUserAgent(ua);
        logEntity.setStatus("FAILURE");
        logEntity.setFailReason(reason);
        logEntity.setCreatedAt(LocalDateTime.now());
        loginLogMapper.insert(logEntity);
    }
}
