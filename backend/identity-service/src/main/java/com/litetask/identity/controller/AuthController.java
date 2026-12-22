package com.litetask.identity.controller;

import com.litetask.identity.application.AuthApplicationService;
import com.litetask.identity.dto.request.*;
import com.litetask.identity.dto.response.AuthMeResponse;
import com.litetask.identity.dto.response.TokenResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/**
 * REST endpoints for the identity domain, rooted at {@code /api/v1/auth}: registration, login,
 * token refresh, logout, current-profile lookup, and password change/forgot/reset. All endpoints
 * delegate to {@link AuthApplicationService}; each is documented for OpenAPI via {@code @Operation}.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Tag(name = "Identity - Auth", description = "Registration, login, tokens, and password management")
public class AuthController {

    private final AuthApplicationService authApplicationService;

    @PostMapping("/register")
    @Operation(summary = "Register a user")
    public TokenResponse register(@Valid @RequestBody RegisterRequest request) {
        log.info("Received registration request for email: {}", request.email());
        return authApplicationService.register(request);
    }

    @PostMapping("/login")
    @Operation(summary = "Login with email and password")
    public TokenResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest servletRequest) {
        log.info("Received login request for email: {}", request.email());
        String ipAddress = servletRequest.getRemoteAddr();
        String userAgent = servletRequest.getHeader("User-Agent");
        return authApplicationService.login(request, ipAddress, userAgent);
    }

    @PostMapping("/refresh")
    @Operation(summary = "Refresh access token")
    public TokenResponse refresh(@Valid @RequestBody RefreshTokenRequest request) {
        log.info("Received refresh token request");
        return authApplicationService.refresh(request);
    }

    @PostMapping("/logout")
    @Operation(summary = "Logout and revoke refresh token")
    public void logout(@Valid @RequestBody LogoutRequest request) {
        log.info("Received logout request");
        authApplicationService.logout(request);
    }

    @GetMapping("/me")
    @Operation(summary = "Get current identity")
    public AuthMeResponse getMe() {
        log.info("Received getMe request");
        return authApplicationService.getMe();
    }

    @PostMapping("/change-password")
    @Operation(summary = "Change current user's password")
    public void changePassword(@Valid @RequestBody ChangePasswordRequest request) {
        log.info("Received change password request");
        authApplicationService.changePassword(request);
    }

    @PostMapping("/forgot-password")
    @Operation(summary = "Request password reset")
    public void forgotPassword(@Valid @RequestBody ForgotPasswordRequest request) {
        log.info("Received forgot password request for email: {}", request.email());
        authApplicationService.forgotPassword(request);
    }

    @PostMapping("/reset-password")
    @Operation(summary = "Reset password with reset token")
    public void resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        log.info("Received reset password request");
        authApplicationService.resetPassword(request);
    }
}
