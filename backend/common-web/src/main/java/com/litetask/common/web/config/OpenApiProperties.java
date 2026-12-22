package com.litetask.common.web.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
/**
 * Configuration properties for the OpenAPI documentation metadata, bound from the
 * {@code litetask.openapi.*} prefix and used by {@link OpenApiAutoConfiguration}.
 */
@ConfigurationProperties(prefix = "litetask.openapi")
public class OpenApiProperties {
    /** Default API title shown in the OpenAPI info section. */
    private String title = "LiteTask API";
    /** Default API description shown in the OpenAPI info section. */
    private String description = "LiteTask service API documentation";
    /** API version string shown in the OpenAPI info section. */
    private String version = "1.0.0";
}
