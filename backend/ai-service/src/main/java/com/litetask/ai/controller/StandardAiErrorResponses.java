package com.litetask.ai.controller;

import com.litetask.common.web.response.ApiResponse;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponses;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Re-usable @ApiResponses metadata documenting the standard error responses every
 * AI endpoint can return. Keeps the controller class readable.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                description = "Empty / blank input",
                content = @Content(schema = @Schema(implementation = ApiResponse.class),
                        examples = @ExampleObject(value = AiOpenApiExamples.ERR_INPUT_EMPTY))),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                description = "Caller cannot access referenced workspace / project / issue",
                content = @Content(schema = @Schema(implementation = ApiResponse.class),
                        examples = @ExampleObject(value = AiOpenApiExamples.ERR_FORBIDDEN))),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                description = "conversationId not found or not owned by caller",
                content = @Content(schema = @Schema(implementation = ApiResponse.class),
                        examples = @ExampleObject(value = AiOpenApiExamples.ERR_CONV_NOT_FOUND))),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                description = "Daily AI quota exceeded",
                content = @Content(schema = @Schema(implementation = ApiResponse.class),
                        examples = @ExampleObject(value = AiOpenApiExamples.ERR_QUOTA))),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "502",
                description = "Upstream LLM provider error or malformed structured response",
                content = @Content(schema = @Schema(implementation = ApiResponse.class),
                        examples = @ExampleObject(value = AiOpenApiExamples.ERR_PROVIDER))),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "504",
                description = "Upstream LLM provider timed out",
                content = @Content(schema = @Schema(implementation = ApiResponse.class),
                        examples = @ExampleObject(value = AiOpenApiExamples.ERR_TIMEOUT)))
})
@interface StandardAiErrorResponses {
}
