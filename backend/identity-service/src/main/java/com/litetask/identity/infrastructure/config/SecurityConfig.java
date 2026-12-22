package com.litetask.identity.infrastructure.config;

import com.litetask.common.security.JwtTokenProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Spring configuration for authentication primitives.
 *
 * <p>Declares the shared {@link PasswordEncoder} used to hash and verify passwords, and the
 * {@link JwtTokenProvider} used to issue and validate access tokens. Both beans are wired from the
 * {@code litetask.jwt.*} properties injected by the Spring environment and are consumed by the
 * registration / login / token-refresh flows in this service.
 */
@Configuration
public class SecurityConfig {

    @Value("${litetask.jwt.secret}")
    private String jwtSecret;

    @Value("${litetask.jwt.expiration-ms}")
    private long jwtExpirationMs;

    /**
     * Creates the application-wide {@link PasswordEncoder}, an instance of {@link BCryptPasswordEncoder}.
     *
     * @return the BCrypt-based {@link PasswordEncoder} used for password hashing and verification
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * Creates the JWT provider that signs and parses access tokens.
     *
     * @return a {@link JwtTokenProvider} configured with the injected {@code litetask.jwt.secret} and
     *         {@code litetask.jwt.expiration-ms} values
     */
    @Bean
    public JwtTokenProvider jwtTokenProvider() {
        return new JwtTokenProvider(jwtSecret, jwtExpirationMs);
    }
}
