package com.litetask.ai.config;

import com.litetask.ai.dto.response.SseEventSchemas;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.media.Schema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Registers the M11 SSE event payload schemas in the OpenAPI document.
 * <p>
 * Springdoc only auto-registers component schemas that are referenced from a request /
 * response declaration. SSE event payloads are emitted as raw JSON inside a
 * {@code text/event-stream} body, so they are otherwise invisible to the spec. We
 * resolve each record into a Swagger {@link Schema} via {@link ModelConverters} and
 * inject them into {@code components/schemas} so client codegen tools can reference
 * {@code SseMetadataPayload} / {@code SseDeltaPayload} / {@code SseDonePayload} /
 * {@code SseErrorPayload} by name.
 */
@Configuration
public class AiSseOpenApiConfig {

    /**
     * Produces an {@link OpenApiCustomizer} that converts each SSE event payload record into
     * a Swagger schema and registers it under {@code components/schemas}, making the event
     * payloads visible to and referenceable by OpenAPI client codegen.
     */
    @Bean
    public OpenApiCustomizer sseEventSchemasCustomizer() {
        return openApi -> {
            ModelConverters converters = ModelConverters.getInstance();
            // Each call returns a Map<String, Schema> keyed by every schema name the
            // converter generated for the type (records typically just one).
            Map<String, Schema> metadata = converters.read(SseEventSchemas.Metadata.class);
            Map<String, Schema> delta = converters.read(SseEventSchemas.Delta.class);
            Map<String, Schema> done = converters.read(SseEventSchemas.Done.class);
            Map<String, Schema> error = converters.read(SseEventSchemas.Error.class);

            if (openApi.getComponents() == null) {
                openApi.components(new io.swagger.v3.oas.models.Components());
            }
            metadata.forEach(openApi.getComponents()::addSchemas);
            delta.forEach(openApi.getComponents()::addSchemas);
            done.forEach(openApi.getComponents()::addSchemas);
            error.forEach(openApi.getComponents()::addSchemas);
        };
    }
}
