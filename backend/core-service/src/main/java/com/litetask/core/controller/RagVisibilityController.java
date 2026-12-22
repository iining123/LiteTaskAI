package com.litetask.core.controller;

import com.litetask.core.application.rag.RagReindexContextService;
import com.litetask.core.application.rag.RagVisibilityService;
import com.litetask.core.dto.request.RagSourceVisibilityRequest;
import com.litetask.core.dto.response.RagSourceVisibilityResponse;
import com.litetask.core.dto.response.WorkspaceReindexContextResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

/**
 * Internal RAG endpoints (plan §10.3 / §10.4). Called by ai-service, not user-facing (no gateway
 * route): service-to-service checks.
 *
 * <ul>
 *   <li>{@code POST /sources/visibility} - batch source-visibility check so a soft-deleted
 *       Issue/Comment whose vector lingers (the {@code rag.*.delete} MQ event is in flight) is
 *       dropped before reaching the prompt (plan §10.4).</li>
 *   <li>{@code GET /workspaces/{workspaceId}/reindex-context} - workspace-scope reindex context so
 *       ai-service can rebuild every project's RAG on {@code workspace.restored} authorized once as
 *       the workspace OWNER/ADMIN, bypassing the per-project membership wall (plan §10.3, blocking
 *       issue #3).</li>
 * </ul>
 */
@RestController
@RequestMapping("/internal/api/v1/rag")
@Tag(name = "Core - Internal RAG", description = "Internal RAG source-visibility and reindex-context (service-to-service)")
public class RagVisibilityController {

    private final RagVisibilityService ragVisibilityService;
    private final RagReindexContextService ragReindexContextService;

    public RagVisibilityController(RagVisibilityService ragVisibilityService,
                                   RagReindexContextService ragReindexContextService) {
        this.ragVisibilityService = ragVisibilityService;
        this.ragReindexContextService = ragReindexContextService;
    }

    @PostMapping("/sources/visibility")
    @Operation(summary = "Batch-check RAG source visibility",
            description = "Returns the subset of ISSUE/COMMENT source ids that are still active (and, "
                    + "for a comment, whose parent issue is active). ai-service drops any candidate "
                    + "whose sourceId is not in the returned set.")
    public RagSourceVisibilityResponse checkVisibility(@RequestBody RagSourceVisibilityRequest request) {
        Set<UUID> visible = ragVisibilityService.checkVisibility(request.sources());
        return new RagSourceVisibilityResponse(visible);
    }

    @GetMapping("/workspaces/{workspaceId}/reindex-context")
    @Operation(summary = "Workspace RAG reindex context",
            description = "Returns the workspace's active projects with their active issue ids and "
                    + "comment refs, so ai-service can rebuild every project's RAG on "
                    + "workspace.restored. Authorized as the workspace OWNER/ADMIN (the restorer) - "
                    + "this bypasses per-project membership (plan §10.3, blocking issue #3).")
    public WorkspaceReindexContextResponse getWorkspaceReindexContext(
            @PathVariable("workspaceId") UUID workspaceId) {
        return ragReindexContextService.getWorkspaceReindexContext(workspaceId);
    }
}

