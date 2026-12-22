package com.litetask.identity.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.identity.application.AuthApplicationService;
import com.litetask.identity.domain.exception.IdentityErrorCode;
import com.litetask.identity.dto.request.*;
import com.litetask.identity.dto.response.AuthMeResponse;
import com.litetask.identity.dto.response.TokenResponse;
import com.litetask.identity.infrastructure.filter.UserContextFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AuthController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
public class AuthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private AuthApplicationService authApplicationService;

    @Test
    void testRegister_success() throws Exception {
        RegisterRequest request = new RegisterRequest("test@example.com", "password123", "Test User");
        TokenResponse response = new TokenResponse("access_tok", "refresh_tok", 7200);

        when(authApplicationService.register(any(RegisterRequest.class))).thenReturn(response);

        mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.accessToken").value("access_tok"))
                .andExpect(jsonPath("$.data.refreshToken").value("refresh_tok"));
    }

    @Test
    void testRegister_validationFailed_returns400() throws Exception {
        RegisterRequest request = new RegisterRequest("invalid-email", "short", ""); // invalid

        mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").exists());
    }

    @Test
    void testLogin_success() throws Exception {
        LoginRequest request = new LoginRequest("test@example.com", "password123");
        TokenResponse response = new TokenResponse("access_tok", "refresh_tok", 7200);

        when(authApplicationService.login(any(LoginRequest.class), any(), any())).thenReturn(response);

        mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request))
                .header("User-Agent", "Mozilla"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.accessToken").value("access_tok"));
    }

    @Test
    void testRefresh_success() throws Exception {
        RefreshTokenRequest request = new RefreshTokenRequest("refresh_token_val");
        TokenResponse response = new TokenResponse("new_access_tok", "new_refresh_tok", 7200);

        when(authApplicationService.refresh(any(RefreshTokenRequest.class))).thenReturn(response);

        mockMvc.perform(post("/api/v1/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.accessToken").value("new_access_tok"));
    }

    @Test
    void testLogout_success() throws Exception {
        LogoutRequest request = new LogoutRequest("refresh_token_val");

        doNothing().when(authApplicationService).logout(any(LogoutRequest.class));

        mockMvc.perform(post("/api/v1/auth/logout")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    void testGetMe_success() throws Exception {
        UUID userId = UUID.randomUUID();
        AuthMeResponse response = new AuthMeResponse(userId, "test@example.com", "Test User", "ACTIVE", null, "Australia/Sydney", "zh-CN");

        when(authApplicationService.getMe()).thenReturn(response);

        mockMvc.perform(get("/api/v1/auth/me")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "test@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.email").value("test@example.com"))
                .andExpect(jsonPath("$.data.displayName").value("Test User"));
    }

    @Test
    void testChangePassword_success() throws Exception {
        ChangePasswordRequest request = new ChangePasswordRequest("old_password", "new_password_123");

        doNothing().when(authApplicationService).changePassword(any(ChangePasswordRequest.class));

        mockMvc.perform(post("/api/v1/auth/change-password")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request))
                .header("X-User-Id", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    void changePassword_wrongOldPassword_returns401() throws Exception {
        ChangePasswordRequest request = new ChangePasswordRequest("wrong_password", "new_password_123");

        doThrow(new BizException(IdentityErrorCode.INVALID_CREDENTIALS))
                .when(authApplicationService).changePassword(any(ChangePasswordRequest.class));

        mockMvc.perform(post("/api/v1/auth/change-password")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request))
                .header("X-User-Id", UUID.randomUUID().toString()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401002))
                .andExpect(jsonPath("$.message").value("Email or password incorrect"));
    }

    @Test
    void testForgotPassword_success() throws Exception {
        ForgotPasswordRequest request = new ForgotPasswordRequest("test@example.com");

        doNothing().when(authApplicationService).forgotPassword(any(ForgotPasswordRequest.class));

        mockMvc.perform(post("/api/v1/auth/forgot-password")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    void testResetPassword_success() throws Exception {
        ResetPasswordRequest request = new ResetPasswordRequest("token_val", "new_password_123");

        doNothing().when(authApplicationService).resetPassword(any(ResetPasswordRequest.class));

        mockMvc.perform(post("/api/v1/auth/reset-password")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }
}
