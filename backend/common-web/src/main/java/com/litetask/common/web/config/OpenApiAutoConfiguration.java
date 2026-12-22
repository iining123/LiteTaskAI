package com.litetask.common.web.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Configuration
@ConditionalOnClass(OpenAPI.class)
@ConditionalOnProperty(prefix = "springdoc.api-docs", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(OpenApiProperties.class)
/**
 * Spring Boot auto-configuration for OpenAPI (springdoc) documentation.
 * <p>
 * Active only when the springdoc {@link OpenAPI} model is on the classpath
 * ({@code @ConditionalOnClass}) and {@code springdoc.api-docs.enabled} is {@code true} or unset.
 * Builds the service {@link OpenAPI} model (title, description, version plus a global bearer-token
 * security scheme) and registers a global {@link OperationCustomizer} that adds the
 * {@link #TRACE_ID_HEADER} request parameter and the standard {@code 401}/{@code 403}/{@code 500}
 * responses to every operation.
 */
public class OpenApiAutoConfiguration {

    /** Name of the global HTTP bearer security scheme declared in the OpenAPI components. */
    public static final String BEARER_AUTH_SCHEME = "bearerAuth";

    /** Trace id header propagated by the gateway and downstream services (see TraceIdFilter). */
    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    /**
     * Builds the service-level {@link OpenAPI} model from {@link OpenApiProperties}, adding a global
     * {@code bearerAuth} HTTP security scheme (JWT bearer format). Declared with
     * {@code @ConditionalOnMissingBean} so a service can supply its own richer model.
     */
    @Bean
    @ConditionalOnMissingBean
    public OpenAPI litetaskOpenApi(OpenApiProperties properties) {
        return new OpenAPI()
                .info(new Info()
                        .title(properties.getTitle())
                        .description(properties.getDescription())
                        .version(properties.getVersion()))
                .components(new Components().addSecuritySchemes(BEARER_AUTH_SCHEME,
                        new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_AUTH_SCHEME));
    }

    /**
     * Applies the M9.6 global documentation conventions to every operation:
     * <ul>
     *     <li>an optional {@code X-Trace-Id} request header, so Swagger callers can supply
     *         and observe a trace id alongside the trace id echoed in the response body;</li>
     *     <li>standard {@code 401}, {@code 403} and {@code 500} response descriptions.</li>
     * </ul>
     * Declared without {@code @ConditionalOnMissingBean} on purpose: springdoc collects and
     * applies every {@link OperationCustomizer} bean, so this composes with any service-specific
     * customizer rather than replacing it. Operations that already declare a given entry keep it.
     */
    @Bean
    public OperationCustomizer litetaskGlobalOperationCustomizer() {
        return (operation, handlerMethod) -> {
            addTraceIdHeader(operation);
            addGlobalResponses(operation);
            return operation;
        };
    }

    private void addTraceIdHeader(Operation operation) {
        List<Parameter> parameters = operation.getParameters();
        if (parameters == null) {
            parameters = new ArrayList<>();
        }
        boolean alreadyDeclared = parameters.stream()
                .anyMatch(p -> TRACE_ID_HEADER.equalsIgnoreCase(p.getName())
                        && "header".equalsIgnoreCase(p.getIn()));
        if (alreadyDeclared) {
            return;
        }
        Parameter traceId = new Parameter()
                .in("header")
                .name(TRACE_ID_HEADER)
                .description("Optional client trace id. If omitted, the gateway generates one and "
                        + "echoes it back in this header and in the response body's traceId field.")
                .required(false)
                .example("lt-20260617-1a2b3c")
                .schema(new StringSchema());
        parameters.add(0, traceId);
        operation.setParameters(parameters);
    }

    private void addGlobalResponses(Operation operation) {
        ApiResponses responses = operation.getResponses();
        if (responses == null) {
            responses = new ApiResponses();
            operation.setResponses(responses);
        }
        responses.computeIfAbsent("401", key -> new ApiResponse()
                .description("Unauthorized - missing or invalid Bearer JWT."));
        responses.computeIfAbsent("403", key -> new ApiResponse()
                .description("Forbidden - authenticated but lacking permission for this resource."));
        responses.computeIfAbsent("500", key -> new ApiResponse()
                .description("Internal server error - unexpected failure; correlate with the returned trace id."));
    }
}
