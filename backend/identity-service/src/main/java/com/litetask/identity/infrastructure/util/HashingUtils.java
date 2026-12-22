package com.litetask.identity.infrastructure.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 hashing utility used to store opaque token values (e.g. refresh tokens) as
 * hex-encoded digests so the raw value is never persisted.
 *
 * <p>Digests are computed over the UTF-8 bytes of the input with no salt; a {@code null} input
 * yields {@code null}.
 */
public class HashingUtils {

    /**
     * Returns the lowercase hex-encoded SHA-256 digest of {@code input}.
     *
     * @param input the value to hash; may be {@code null}
     * @return the hex digest, or {@code null} when {@code input} is {@code null}
     * @throws RuntimeException if the SHA-256 algorithm is unavailable on the runtime
     */
    public static String sha256(String input) {
        if (input == null) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 digest algorithm not found", e);
        }
    }
}
