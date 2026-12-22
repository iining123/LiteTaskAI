package com.litetask.common.ai.config;

import com.litetask.common.ai.ModelProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the common-ai configuration bean ({@link ModelProperties}) so that the
 * {@code litetask.ai.*} provider metadata is bound and available to every service that
 * depends on the common-ai module. Referenced from
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}.
 */
@Configuration
@EnableConfigurationProperties(ModelProperties.class)
public class CommonAiAutoConfiguration {
}
