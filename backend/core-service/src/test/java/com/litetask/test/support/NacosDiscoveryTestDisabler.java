package com.litetask.test.support;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Disables Spring Cloud / Nacos discovery for tests without shadowing core-service's main
 * {@code application.yml}. Tests that need live discovery can opt out explicitly.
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
