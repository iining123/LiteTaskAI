package com.litetask.test.support;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Disables Spring Cloud / Nacos service discovery for tests by default, so that
 * {@code @SpringBootTest} does not try to contact Nacos and auto-register at context
 * startup (which fails with "Client not connected" when no Nacos is running).
 *
 * <p>This is the test-side counterpart of adding {@code spring-cloud-starter-alibaba-nacos-discovery}
 * to a service POM. Unlike a test {@code application.yml}, it does NOT shadow the main
 * {@code application.yml} (Spring Boot's ConfigData loader only resolves the first
 * {@code application.yml} on the classpath, and {@code target/test-classes} precedes
 * {@code target/classes} — so a test {@code application.yml} would drop every property
 * the main file defines, e.g. {@code litetask.core-service.url}). This post-processor
 * instead contributes lowest-priority defaults, leaving all real config intact.
 *
 * <p>Tests that genuinely need a live Nacos connection set
 * {@code litetask.test.nacos-discovery.enabled=true} to opt out.
 */
public class NacosDiscoveryTestDisabler implements EnvironmentPostProcessor {

    static final String OPT_OUT = "litetask.test.nacos-discovery.enabled";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.getProperty(OPT_OUT, Boolean.class, false)) {
            return;
        }
        environment.getPropertySources().addLast(new MapPropertySource(
                "litetaskTestNacosDiscoveryDisabled",
                Map.of(
                        "spring.cloud.nacos.discovery.enabled", "false",
                        "spring.cloud.discovery.enabled", "false"
                )));
    }
}
