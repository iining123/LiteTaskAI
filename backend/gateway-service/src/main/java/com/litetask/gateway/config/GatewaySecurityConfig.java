package com.litetask.gateway.config;

import com.litetask.common.security.JwtTokenProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the shared {@link JwtTokenProvider} bean from {@code litetask.jwt.*} configuration,
 * which the gateway uses to validate incoming bearer tokens.
 */
@Configuration
public class GatewaySecurityConfig {

    @Value("${litetask.jwt.secret}")
    private String secret;

    @Value("${litetask.jwt.expiration-ms}")
    private long expirationMs;

    @Bean
    public JwtTokenProvider jwtTokenProvider() {
        return new JwtTokenProvider(secret, expirationMs);
    }
}
