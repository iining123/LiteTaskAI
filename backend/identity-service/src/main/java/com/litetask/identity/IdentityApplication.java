package com.litetask.identity;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot bootstrap entry point for identity-service. Owns the authentication domain for
 * LiteTask: user registration, JWT access/refresh token issuance and rotation, logout, password
 * change/forgot/reset, and login audit logging.
 */
@SpringBootApplication
public class IdentityApplication {
    public static void main(String[] args) {
        SpringApplication.run(IdentityApplication.class, args);
    }
}
