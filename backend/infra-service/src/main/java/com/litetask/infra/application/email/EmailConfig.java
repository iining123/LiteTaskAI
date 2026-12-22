package com.litetask.infra.application.email;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration for outbound email. Registers {@link MailProperties} as a
 * {@code @ConfigurationProperties} bean bound to the {@code litetask.mail} prefix, exposing the
 * sender address and password-reset base URL to {@link EmailApplicationService}. SMTP transport
 * itself is provided by Spring Boot's {@code spring.mail.*} auto-configuration through the injected
 * {@code JavaMailSender}.
 */
@Configuration
@EnableConfigurationProperties(MailProperties.class)
public class EmailConfig {
}
