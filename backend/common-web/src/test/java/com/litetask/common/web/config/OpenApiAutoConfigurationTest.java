package com.litetask.common.web.config;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OperationCustomizer;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiAutoConfigurationTest {

    private final OpenApiAutoConfiguration configuration = new OpenApiAutoConfiguration();

    private Operation customize(Operation operation) {
        OperationCustomizer customizer = configuration.litetaskGlobalOperationCustomizer();
        return customizer.customize(operation, null);
    }

    @Test
    void addsTraceIdHeaderParameter() {
        Operation operation = customize(new Operation());

        assertThat(operation.getParameters()).isNotNull();
        Parameter header = operation.getParameters().get(0);
        assertThat(header.getIn()).isEqualTo("header");
        assertThat(header.getName()).isEqualTo(OpenApiAutoConfiguration.TRACE_ID_HEADER);
        assertThat(header.getRequired()).isFalse();
    }

    @Test
    void addsGlobalErrorResponses() {
        ApiResponses responses = customize(new Operation()).getResponses();

        assertThat(responses).containsKeys("401", "403", "500");
        assertThat(responses.get("401").getDescription()).contains("Unauthorized");
        assertThat(responses.get("403").getDescription()).contains("Forbidden");
        assertThat(responses.get("500").getDescription()).contains("Internal server error");
    }

    @Test
    void preservesExistingResponses() {
        Operation operation = new Operation();
        operation.setResponses(new ApiResponses()
                .addApiResponse("500", new ApiResponse().description("My custom 500")));

        ApiResponses responses = customize(operation).getResponses();

        // existing 500 must not be overwritten; the standard 401/403 are still added
        assertThat(responses.get("500").getDescription()).isEqualTo("My custom 500");
        assertThat(responses).containsKeys("401", "403");
    }

    @Test
    void isIdempotentForTraceIdHeader() {
        Operation once = customize(new Operation());
        Operation twice = customize(once);

        long traceIdHeaders = twice.getParameters().stream()
                .filter(p -> OpenApiAutoConfiguration.TRACE_ID_HEADER.equalsIgnoreCase(p.getName())
                        && "header".equalsIgnoreCase(p.getIn()))
                .count();
        assertThat(traceIdHeaders).isEqualTo(1);
    }
}
