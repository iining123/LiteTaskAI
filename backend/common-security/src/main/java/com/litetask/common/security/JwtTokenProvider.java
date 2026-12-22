package com.litetask.common.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;
import javax.crypto.SecretKey;

/**
 * Generates, parses and validates HMAC-signed JSON Web Tokens for authenticated callers.
 *
 * <p>The HMAC signing key is derived from the {@code secret} supplied to the constructor:
 * its UTF-8 bytes are used as-is, or zero-padded up to 32 bytes when shorter, and wrapped
 * with {@code Keys.hmacShaKeyFor}. A 32-byte key selects HMAC-SHA-256 (HS256) in the
 * underlying jjwt library. For real security the configured secret should be at least 32
 * random bytes; padding only keeps short secrets usable, it does not make them strong.</p>
 *
 * <p>Each token carries the user's id as the JWT subject plus {@code email} and
 * {@code displayName} claims, an issued-at timestamp, and an expiration set to
 * {@code now + expirationMs}. No issuer or audience is set, so neither parsing nor
 * validation checks an {@code iss}/{@code aud} claim.</p>
 *
 * <p>Tokens are validated strictly by signature and expiry. {@link #validateToken(String)}
 * reports the outcome as a boolean and never throws, whereas {@link #parseToken(String)}
 * returns the claims or throws on any invalid token.</p>
 */
public class JwtTokenProvider {
    private final SecretKey key;
    private final long expirationMs;

    /**
     * Creates a provider bound to the given secret and token lifetime.
     *
     * @param secret the shared signing secret, never logged; shorter values are
     *               zero-padded to 32 bytes before deriving the HMAC key
     * @param expirationMs token lifetime in milliseconds from the issue time
     */
    public JwtTokenProvider(String secret, long expirationMs) {
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            byte[] padded = new byte[32];
            System.arraycopy(secretBytes, 0, padded, 0, secretBytes.length);
            secretBytes = padded;
        }
        this.key = Keys.hmacShaKeyFor(secretBytes);
        this.expirationMs = expirationMs;
    }

    /**
     * Creates a signed JWT identifying the given caller.
     *
     * @param userId the caller's user id, stored as the token subject
     * @param email the caller's email, stored as the {@code email} claim (may be
     *              {@code null})
     * @param displayName the caller's display name, stored as the {@code displayName}
     *                    claim (may be {@code null})
     * @return the compact, signed JWT string
     */
    public String generateToken(UUID userId, String email, String displayName) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expirationMs);

        return Jwts.builder()
                .subject(userId.toString())
                .claim("email", email)
                .claim("displayName", displayName)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(key)
                .compact();
    }

    /**
     * Verifies the token's signature and expiry and returns its payload.
     *
     * @param token the JWT to parse
     * @return the token's claims, including the {@code sub} (user id), {@code email},
     *         {@code displayName}, {@code iat} and {@code exp} values
     * @throws io.jsonwebtoken.JwtException (or a subclass, e.g. for an expired token) if
     *         the token is malformed, tampered with, or past its expiration
     */
    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /**
     * Checks whether the given token is well-formed, correctly signed and not expired.
     *
     * <p>This is a safe, non-throwing variant of {@link #parseToken(String)}; any parsing,
     * signature or expiry failure simply results in {@code false}.</p>
     *
     * @param token the JWT to validate
     * @return {@code true} if the token verifies against the configured key and has not
     *         expired, {@code false} otherwise
     */
    public boolean validateToken(String token) {
        try {
            Jwts.parser().verifyWith(key).build().parseSignedClaims(token);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
