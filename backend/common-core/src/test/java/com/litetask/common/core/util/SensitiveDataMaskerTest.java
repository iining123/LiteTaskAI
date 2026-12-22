package com.litetask.common.core.util;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class SensitiveDataMaskerTest {

    @Test
    public void testMaskSensitiveKeys() {
        assertEquals("my****rd", SensitiveDataMasker.mask("password", "mypassword"));
        assertEquals("my****23", SensitiveDataMasker.mask("TOKEN", "mytoken123"));
        assertEquals("Be****ng", SensitiveDataMasker.mask("Authorization", "Bearer something"));
        assertEquals("se****id", SensitiveDataMasker.mask("cookie", "session_id"));
        assertEquals("my****et", SensitiveDataMasker.mask("SECRET", "mysecret"));
        assertEquals("my****ey", SensitiveDataMasker.mask("apiKey", "myapikey"));
    }

    @Test
    public void testMaskNewSensitiveFields() {
        assertEquals("ol****rd", SensitiveDataMasker.mask("oldPassword", "oldpassword"));
        assertEquals("ne****rd", SensitiveDataMasker.mask("newPassword", "newpassword"));
        assertEquals("co****rd", SensitiveDataMasker.mask("confirmPassword", "confirmpassword"));
        assertEquals("ey****en", SensitiveDataMasker.mask("accessToken", "eyJhbGciOiJIUzI1NiJ9.token"));
        assertEquals("re****ue", SensitiveDataMasker.mask("refreshToken", "refresh_token_value"));
        assertEquals("cl****et", SensitiveDataMasker.mask("clientSecret", "clientsecret"));
        assertEquals("pr****23", SensitiveDataMasker.mask("privateKey", "privatekey123"));
        assertEquals("se****bc", SensitiveDataMasker.mask("set-cookie", "session_id=abc"));
    }

    @Test
    public void testShortValuesFullyMasked() {
        assertEquals("******", SensitiveDataMasker.mask("password", "abc"));
        assertEquals("******", SensitiveDataMasker.mask("token", "12345"));
        assertEquals("******", SensitiveDataMasker.mask("secret", "abc123"));
    }

    @Test
    public void testNotMaskNonSensitiveKeys() {
        assertEquals("myusername", SensitiveDataMasker.mask("username", "myusername"));
        assertEquals("user1", SensitiveDataMasker.mask("userId", "user1"));
        assertEquals("123", SensitiveDataMasker.mask("age", "123"));
        assertEquals("123", SensitiveDataMasker.mask(null, "123"));
        assertNull(SensitiveDataMasker.mask("username", null));
    }

    @Test
    public void testMaskJsonBody() {
        String json = "{\"email\":\"adam@example.com\",\"password\":\"SecretPass123\",\"displayName\":\"Adam\"}";
        String masked = SensitiveDataMasker.maskBody(json);
        assertTrue(masked.contains("adam@example.com"), "non-sensitive field should remain");
        assertFalse(masked.contains("SecretPass123"), "password value should be masked");
        assertTrue(masked.contains("Se****23"), "masked password should show prefix/suffix");
        assertTrue(masked.contains("Adam"), "non-sensitive field should remain");
    }

    @Test
    public void testMaskJsonBodyMultipleSensitiveFields() {
        String json = "{\"accessToken\":\"eyJhbGciOiJIUzI1NiJ9.payload\",\"refreshToken\":\"rt_1234567890\",\"userId\":\"user-1\"}";
        String masked = SensitiveDataMasker.maskBody(json);
        assertFalse(masked.contains("eyJhbGciOiJIUzI1NiJ9.payload"), "accessToken should be masked");
        assertFalse(masked.contains("rt_1234567890"), "refreshToken should be masked");
        assertTrue(masked.contains("user-1"), "userId should remain");
    }

    @Test
    public void testMaskJsonBodyCaseInsensitive() {
        String json = "{\"Password\":\"mypassword123\",\"TOKEN\":\"mytoken456\"}";
        String masked = SensitiveDataMasker.maskBody(json);
        assertFalse(masked.contains("mypassword123"), "Password should be masked (case-insensitive)");
        assertFalse(masked.contains("mytoken456"), "TOKEN should be masked (case-insensitive)");
    }

    @Test
    public void testMaskFormBody() {
        String form = "email=adam@example.com&password=SecretPass123&name=Adam";
        String masked = SensitiveDataMasker.maskBody(form);
        assertTrue(masked.contains("adam@example.com"), "email should remain");
        assertFalse(masked.contains("SecretPass123"), "password should be masked");
        assertTrue(masked.contains("Adam"), "name should remain");
    }

    @Test
    public void testMaskBodyNonJsonNonForm() {
        String plain = "just a plain text body";
        assertEquals(plain, SensitiveDataMasker.maskBody(plain));
    }

    @Test
    public void testFreeFormJwtIsScrubbedFromAnyBody() {
        // A JWT embedded as a value of a non-sensitive-named field must still be scrubbed.
        String json = "{\"note\":\"my jwt is eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dummysig and i forgot\"}";
        String masked = SensitiveDataMasker.maskBody(json);
        assertFalse(masked.contains("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dummysig"),
                "raw JWT must be scrubbed even from non-sensitive fields");
        assertTrue(masked.contains("[REDACTED-JWT]"));
    }

    @Test
    public void testFreeFormBearerIsScrubbedFromAnyBody() {
        String json = "{\"note\":\"hello Bearer abc.def.ghi please use it\"}";
        String masked = SensitiveDataMasker.maskBody(json);
        assertFalse(masked.contains("Bearer abc.def.ghi"), "free-form Bearer values must be redacted");
        assertTrue(masked.contains("Bearer [REDACTED]"));
    }

    @Test
    public void testFreeFormOpenAiKeyIsScrubbed() {
        String json = "{\"note\":\"use sk-AbCdEfGhIjKlMnOpQrStUvWxYz123456 quickly\"}";
        String masked = SensitiveDataMasker.maskBody(json);
        assertFalse(masked.contains("sk-AbCdEfGhIjKlMnOpQrStUvWxYz123456"));
        assertTrue(masked.contains("[REDACTED-APIKEY]"));
    }

    @Test
    public void testMaskKeyDetectsRawJwtValueEvenWithInnocuousHeaderName() {
        // X-Custom-Header carries a stolen JWT — the keyed list does not match, but the
        // value-pattern detector must still kick in.
        String header = "X-Custom-Header";
        String value = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dummysig";
        String masked = SensitiveDataMasker.mask(header, value);
        assertNotEquals(value, masked, "value-pattern detector should mask a raw JWT");
    }

    @Test
    public void testRefreshTokenAliasesAreMasked() {
        assertEquals("rt****en", SensitiveDataMasker.mask("idToken", "rt_anothertoken"));
        assertEquals("rt****ue", SensitiveDataMasker.mask("resetToken", "rt_token_value"));
        assertEquals("ab****yz", SensitiveDataMasker.mask("X-API-Key", "abcdefghijklmnopqrstuvwxyz"));
        assertEquals("ab****yz", SensitiveDataMasker.mask("proxy-authorization", "abcdefghijklmnopqrstuvwxyz"));
    }

    @Test
    public void testMaskBodyNullAndEmpty() {
        assertNull(SensitiveDataMasker.maskBody(null));
        assertEquals("", SensitiveDataMasker.maskBody(""));
    }
}
