package com.litetask.ai.controller;

import com.litetask.ai.rag.RagAskService;
import com.litetask.ai.rag.RagReindexService;
import com.litetask.ai.rag.dto.RagAskRequest;
import com.litetask.ai.rag.dto.RagAskResponse;
import com.litetask.ai.rag.dto.RagReindexJobResponse;
import com.litetask.common.web.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * M12 RAG project Q&A + reindex endpoints.
 *
 * <p>Both endpoints require project membership (enforced via {@code AiPermissionService}, which
 * delegates to core-service's {@code /access} and fail-closes). The vector search is additionally
 * scoped by {@code (workspaceId, projectId)} metadata, so an unauthorized caller can neither ask
 * nor reindex another project's knowledge base.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/ai")
@Tag(name = "AI - RAG",
        description = "Project-context RAG Q&A and reindex. Retrieval is scoped by workspaceId/projectId; "
                + "unauthorized callers receive 403.")
public class RagAskController {

    private final RagAskService ragAskService;
    private final RagReindexService ragReindexService;

    @PostMapping("/projects/{projectId}/retrieve")
    @Operation(summary = "Retrieve original project evidence without chat generation")
    public com.litetask.ai.rag.dto.RagRetrievalResponse retrieve(
            @PathVariable("projectId") UUID projectId,
            @Valid @RequestBody RagAskRequest request) {
        return ragAskService.retrieve(projectId, request);
    }

    @PostMapping("/projects/{projectId}/ask")
    @Operation(summary = "Ask a question against a project's knowledge base (RAG)",
            description = "Retrieves the top-K most similar project sources (Issue / Comment / Document "
                    + "chunks) scoped by workspaceId+projectId, then calls the chat model with the "
                    + "retrieved context and returns the answer plus the sources. When no sources are "
                    + "found a canned \"no evidence\" answer is returned without calling the model. "
                    + "Requires project membership.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.RAG_ASK_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
            description = "Answer with sources, or the no-evidence canned answer",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = {
                            @ExampleObject(name = "answerWithSources", value = AiOpenApiExamples.RAG_ASK_RESPONSE),
                            @ExampleObject(name = "noEvidence", value = AiOpenApiExamples.RAG_ASK_NO_EVIDENCE)
                    }))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "Caller cannot access the project knowledge base",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.ERR_FORBIDDEN)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "415",
            description = "Document content type not supported for RAG extraction",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.ERR_RAG_UNSUPPORTED)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "502",
            description = "Document extraction or embedding failure; or a referenced document has not "
                    + "finished indexing yet",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = {
                            @ExampleObject(name = "extractionFailed", value = AiOpenApiExamples.ERR_RAG_EXTRACTION),
                            @ExampleObject(name = "embeddingFailed", value = AiOpenApiExamples.ERR_RAG_EMBEDDING),
                            @ExampleObject(name = "documentNotIndexed", value = AiOpenApiExamples.ERR_RAG_DOC_NOT_INDEXED)
                    }))
    @StandardAiErrorResponses
    public RagAskResponse ask(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
                              @Valid @RequestBody RagAskRequest request) {
        return ragAskService.ask(projectId, request);
    }

    @PostMapping("/projects/{projectId}/rag/reindex")
    @Operation(summary = "Reindex a project's RAG knowledge base",
            description = "Re-indexes every Issue, Comment and Project Document in the project. "
                    + "Indexing runs on the RAG executor; the response returns a summary of how many "
                    + "sources were reindexed / failed. Requires project membership.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    required = false,
                    content = @Content(examples = @ExampleObject(value = AiOpenApiExamples.RAG_REINDEX_REQUEST))))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
            description = "Reindex job summary",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.RAG_REINDEX_RESPONSE)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "Caller cannot access the project knowledge base",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.ERR_FORBIDDEN)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "502",
            description = "Embedding failure while reindexing sources",
            content = @Content(schema = @Schema(implementation = ApiResponse.class),
                    examples = @ExampleObject(value = AiOpenApiExamples.ERR_RAG_EMBEDDING)))
    @StandardAiErrorResponses
    public RagReindexJobResponse reindex(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
                                         @RequestBody(required = false) com.litetask.ai.rag.dto.RagReindexRequest request) {
        return ragReindexService.reindex(projectId);
    }
}
