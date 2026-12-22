package com.litetask.common.ai;

import com.litetask.common.ai.support.AiLogSanitizer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommonAiTest {

    @Test
    void modelPropertiesDefaults() {
        ModelProperties props = new ModelProperties();
        assertEquals("stub", props.getProvider());
        assertEquals("stub://local", props.getBaseUrl());
        assertEquals("stub-chat", props.getChatModel());
        assertEquals(8192, props.getContextWindow());
        assertEquals(200, props.getDailyQuotaPerUser());
        assertEquals(1024, props.getMaxOutputTokens());
        assertEquals(java.time.Duration.ofSeconds(30), props.getTimeout());
    }

    @Test
    void digestNeverLeaksContent() {
        String digest = AiLogSanitizer.digest("super secret prompt content");
        assertFalse(digest.contains("super"));
        assertTrue(digest.contains("len="));
        assertTrue(digest.contains("hash="));
    }

    @Test
    void digestHandlesNullAndEmpty() {
        assertEquals("<null>", AiLogSanitizer.digest(null));
        assertEquals("<empty>", AiLogSanitizer.digest(""));
    }

    @Test
    void sanitizeStripsApiKey() {
        String input = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig and api_key=sk-abc1234567";
        String out = AiLogSanitizer.sanitize(input);
        assertFalse(out.contains("sk-abc1234567"));
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9.payload.sig"));
        assertTrue(out.contains(AiLogSanitizer.REDACTED));
    }

    @Test
    void sanitizeStripsEmbeddingVectors() {
        String input = "vector=[0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7]";
        String out = AiLogSanitizer.sanitize(input);
        assertFalse(out.contains("0.1, 0.2, 0.3"));
        assertNotEquals(input, out);
    }

    @Test
    void safeMessageMetaContainsNoContent() {
        String meta = AiLogSanitizer.safeMessageMeta("user", 42);
        assertEquals("role=user,len=42", meta);
    }

    @Test
    void safeMessageStripsLongQuotedBlocks() {
        // Provider exception that echoes a 200-char prompt back to the caller. We must
        // never let that block reach the log file.
        String secret = "a".repeat(200);
        String exMsg = "OpenAI returned 400: bad request body=\"" + secret + "\"";
        String safe = AiLogSanitizer.safeMessage(exMsg);
        assertFalse(safe.contains(secret));
        assertTrue(safe.contains(AiLogSanitizer.REDACTED));
    }

    @Test
    void safeMessageTruncatesLongMessages() {
        String longMsg = "x".repeat(1000);
        String safe = AiLogSanitizer.safeMessage(longMsg);
        assertTrue(safe.length() <= AiLogSanitizer.MAX_SAFE_MESSAGE_LENGTH + 20);
        assertTrue(safe.endsWith("(truncated)"));
    }

    @Test
    void safeMessageHandlesNullAndEmpty() {
        assertEquals("<null>", AiLogSanitizer.safeMessage(null));
        assertEquals("<empty>", AiLogSanitizer.safeMessage(""));
    }

    @Test
    void safeMessageStripsApiKey() {
        String safe = AiLogSanitizer.safeMessage("auth failed: api_key=sk-superSECRETabc12345");
        assertFalse(safe.contains("sk-superSECRETabc12345"));
    }
}
