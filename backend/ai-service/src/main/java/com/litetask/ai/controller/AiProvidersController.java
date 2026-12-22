package com.litetask.ai.controller;

import com.litetask.ai.config.ModelCapabilityResolver;
import com.litetask.common.ai.ModelCapability;
import com.litetask.common.web.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only provider metadata endpoints. Exposes the currently configured LLM provider,
 * base URL, chat model and safe capability flags without ever leaking API keys or secrets.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/ai/providers")
@Tag(name = "AI - Providers", description = "Read-only AI provider and model capability metadata. No API keys are exposed.")
public class AiProvidersController {

    private final ModelCapabilityResolver capabilityResolver;

    @GetMapping("/current")
    @Operation(summary = "Get current AI provider capability",
            description = "Returns the currently configured provider, base URL, chat model, context window and safe capability flags. "
                    + "The response never contains api-key, secret or Authorization values. "
                    + "The dev profile uses the configured OpenAI-compatible provider; test fakes are test-only.",
            responses = @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
                    description = "Current provider capability",
                    content = @Content(schema = @Schema(implementation = ApiResponse.class),
                            examples = @ExampleObject(value = AiOpenApiExamples.PROVIDER_CURRENT_RESPONSE))))
    public ModelCapability current() {
        return capabilityResolver.current();
    }
}
