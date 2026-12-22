package com.litetask.ai.controller;

import com.litetask.ai.application.AiAssistService;
import com.litetask.ai.application.AiAssistStreamService;
import com.litetask.ai.dto.request.AssistRequest;
import com.litetask.ai.dto.request.BreakdownIssueRequest;
import com.litetask.ai.dto.request.GenerateIssuesRequest;
import com.litetask.ai.dto.request.SummarizeIssueRequest;
import com.litetask.ai.dto.request.WeeklyReportRequest;
import com.litetask.ai.dto.response.AiTextResponse;
import com.litetask.ai.dto.response.BreakdownResponse;
import com.litetask.ai.dto.response.GenerateIssuesResponse;
import com.litetask.common.web.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

/**
 * AI assist endpoints for LLM-powered suggestions: free-form chat, issue generation,
 * parent-issue breakdown, issue summarization and weekly project reports.
 *
 * <p>Most endpoints return JSON; {@code /assist/stream} streams Server-Sent Events (SSE).
 * All operations call an LLM provider via Spring AI and return suggestions only —
 * ai-service never writes to core business tables.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/ai")
@Tag(name = "AI - Assist",
        description = "Spring-AI backed assistant operations. AI never writes core tables; it only returns suggestions.")
public class AiAssistController {

    private final AiAssistService aiAssistService;
    private final AiAssistStreamService aiAssistStreamService;

    @PostMapping("/assist")
    @Operation(summary = "Free-form AI assistant chat",
            description = "Free-form chat. The optional conversationId continues an existing thread; the server validates ownership.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.ASSIST_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Successful AI response",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.ASSIST_RESPONSE)))
    @StandardAiErrorResponses
    public AiTextResponse assist(@Valid @RequestBody AssistRequest req) {
        return aiAssistService.assist(req);
    }

    /**
     * SSE streaming variant of {@code /assist}. Returns {@code text/event-stream} with the
     * five lifecycle events: {@code metadata}, {@code delta}, {@code done}, {@code error}.
     * Spring AI's {@link org.springframework.ai.chat.client.ChatClient#stream()} drives the
     * upstream call - we never write our own OpenAI SSE chunk parser.
     * <p>
     * Recommended client: {@code curl -N} or a fetch-stream / EventSource client.
     * Swagger UI cannot render the stream interactively; use it only for the schema.
     */
    @PostMapping(value = "/assist/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Free-form AI assistant chat (SSE streaming)",
            description = "Server-Sent Events stream. Five event types: `metadata` (sent first; "
                    + "carries conversationId / provider / model / timeoutSeconds), `delta` "
                    + "(repeated; `{\"text\":\"...\"}`), `done` (sent on success; carries "
                    + "finishReason / totalChars / deltaCount / totalTokens), `error` (sent on "
                    + "upstream failure; carries `errorCode` / `message`). Client disconnect "
                    + "and request timeout both release the per-user SSE concurrency slot.\n\n"
                    + "Debug example:\n\n"
                    + "```\n"
                    + "curl -N -X POST http://localhost:8084/api/v1/ai/assist/stream \\\n"
                    + "  -H 'Content-Type: application/json' \\\n"
                    + "  -H 'X-User-Id: <uuid>' \\\n"
                    + "  -d '{\"prompt\":\"hello\"}'\n"
                    + "```\n\n"
                    + "Note: Swagger UI does not render SSE streams interactively; use curl -N "
                    + "or a fetch-stream / EventSource client to test.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.ASSIST_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
            description = "SSE stream of metadata / delta / done (success) or metadata / error (failure) events. "
                    + "Content-Type is text/event-stream. Payload schemas are published as "
                    + "SseMetadataPayload / SseDeltaPayload / SseDonePayload / SseErrorPayload.",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
                    examples = @ExampleObject(value = AiOpenApiExamples.STREAM_RESPONSE)))
    @StandardAiErrorResponses
    public SseEmitter streamAssist(@Valid @RequestBody AssistRequest req) {
        return aiAssistStreamService.stream(req);
    }

    @PostMapping("/issues/generate")
    @Operation(summary = "Generate suggested issues from a requirement",
            description = "Returns suggested issues only. ai-service does not persist them.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.GENERATE_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Suggestions generated",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.GENERATE_RESPONSE)))
    @StandardAiErrorResponses
    public GenerateIssuesResponse generateIssues(@Valid @RequestBody GenerateIssuesRequest req) {
        return aiAssistService.generateIssues(req);
    }

    @PostMapping("/issues/{issueId}/breakdown")
    @Operation(summary = "Break a parent issue into suggested sub-issues",
            description = "ai-service authorizes against core-service, fetches the parent issue, and returns suggestions only.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.BREAKDOWN_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Sub-issue suggestions returned",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.BREAKDOWN_RESPONSE)))
    @StandardAiErrorResponses
    public BreakdownResponse breakdownIssue(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @RequestBody(required = false) @Valid BreakdownIssueRequest options) {
        return aiAssistService.breakdown(issueId, options);
    }

    @PostMapping("/issues/{issueId}/summarize")
    @Operation(summary = "Summarize an issue",
            description = "ai-service authorizes the caller and pulls the canonical issue title/description from core-service.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.SUMMARY_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Summary returned",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.SUMMARY_RESPONSE)))
    @StandardAiErrorResponses
    public AiTextResponse summarizeIssue(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @RequestBody(required = false) @Valid SummarizeIssueRequest req) {
        return aiAssistService.summarize(issueId, req);
    }

    @PostMapping("/projects/{projectId}/weekly-report")
    @Operation(summary = "Generate a weekly project report",
            description = "Generates a markdown report from caller-supplied weekly summaries.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.WEEKLY_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Weekly report returned",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.WEEKLY_RESPONSE)))
    @StandardAiErrorResponses
    public AiTextResponse weeklyReport(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Valid @RequestBody WeeklyReportRequest req) {
        return aiAssistService.weeklyReport(projectId, req);
    }
}
