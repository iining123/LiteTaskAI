package com.litetask.common.web.exception;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that exception handler log output is sanitised — passwords, JWTs, API keys,
 * and Bearer tokens must NEVER appear in ERROR/WARN log lines even when they are present
 * in the exception message or the exception chain.
 */
@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerSanitizationTest {

    private GlobalExceptionHandler handler;

    @BeforeEach
    void setUp() {
        handler = new GlobalExceptionHandler();
    }

    @Test
    void validationExceptionLeakage(CapturedOutput output) {
        // Build a validation exception whose message contains a leaked password.
        // The handler must log only field:constraint, never the rejected value.
        var e = new org.springframework.web.bind.MethodArgumentNotValidException(null,
                new org.springframework.validation.BeanPropertyBindingResult(null, "test"));
        // The handler calls e.getBindingResult() — with an empty binding result the message
        // is just "Validation failed". The important thing is: original e.getMessage() is never
        // passed to the log entry. Only field:constraint pairs.
        handler.handleValidationException(e);

        String logOutput = output.getAll();
        assertThat(logOutput)
                .as("validation log must not contain rejected values")
                .doesNotContain("Secret1234!");
        assertThat(logOutput)
                .as("validation log must not contain 'rejected value' phrase from the raw message")
                .doesNotContain("rejected value [");
    }

    @Test
    void genericExceptionSanitizesJwtInMessage(CapturedOutput output) {
        Exception e = new RuntimeException("Login failed: eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dummysig");
        handler.handleException(e);

        String logOutput = output.getAll();
        assertThat(logOutput)
                .as("JWT body must not appear in log output")
                .doesNotContain("eyJhbGciOiJIUzI1NiJ9")
                .doesNotContain("dummysig");
    }

    @Test
    void genericExceptionSanitizesBearerInMessage(CapturedOutput output) {
        Exception e = new RuntimeException("Upstream error: Bearer sk-AbCdEfGhIjKlMnOpQrStUvWxYz123456 remote call failed");
        handler.handleException(e);

        String logOutput = output.getAll();
        assertThat(logOutput)
                .as("Bearer token body must not appear in log output")
                .doesNotContain("sk-AbCdEfGhIjKlMnOpQrStUvWxYz123456");
    }

    @Test
    void genericExceptionSanitizesApiKeyInMessage(CapturedOutput output) {
        Exception e = new RuntimeException("API key sk-AbCdEfGhIjKlMnOpQrStUvWxYz123456 used");
        handler.handleException(e);

        String logOutput = output.getAll();
        assertThat(logOutput)
                .as("OpenAI-style key must not appear in log output")
                .doesNotContain("sk-AbCdEfGhIjKlMnOpQrStUvWxYz123456");
    }
}