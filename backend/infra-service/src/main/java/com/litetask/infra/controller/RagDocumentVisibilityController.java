package com.litetask.infra.controller;

import com.litetask.infra.application.document.ProjectDocumentApplicationService;
import com.litetask.infra.application.document.RagDocumentVisibilityService;
import com.litetask.infra.dto.request.RagDocumentVisibilityRequest;
import com.litetask.infra.dto.response.RagDocumentVisibilityResponse;
import com.litetask.infra.dto.response.WorkspaceDocumentRagContextResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

/**
 * Internal RAG document endpoints (plan §10.3 / §10.4). Called by ai-service, not user-facing (no
 * gateway route): service-to-service.
 *
 * <ul>
 *   <li>{@code POST /documents/visibility} - batch document-visibility check so a soft-deleted
 *       Project Document whose vector lingers is dropped before reaching the prompt (plan §10.4).</li>
 *   <li>{@code GET /workspaces/{workspaceId}/documents/rag-context} - workspace-scope document
 *       storage context so ai-service can rebuild every project's Document vectors on
 *       {@code workspace.restored} authorized as the workspace OWNER/ADMIN (plan §10.3, blocking
 *       issue #3).</li>
 * </ul>
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/api/v1/rag")
@Tag(name = "Infra - Internal RAG", description = "Internal RAG document-visibility and reindex-context (service-to-service)")
public class RagDocumentVisibilityController {

    private final RagDocumentVisibilityService ragDocumentVisibilityService;
    private final ProjectDocumentApplicationService projectDocumentApplicationService;

    @PostMapping("/documents/visibility")
    @Operation(summary = "Batch-check RAG document visibility",
            description = "Returns the subset of document ids whose project_documents row is still active.")
    public RagDocumentVisibilityResponse checkVisibility(@RequestBody RagDocumentVisibilityRequest request) {
        Set<UUID> visible = ragDocumentVisibilityService.checkVisibility(request.documentIds());
        return new RagDocumentVisibilityResponse(visible);
    }

    @GetMapping("/workspaces/{workspaceId}/documents/rag-context")
    @Operation(summary = "Workspace document RAG reindex context",
            description = "Returns the storage context for every non-deleted project document in the "
                    + "workspace, so ai-service can rebuild all projects' Document vectors on "
                    + "workspace.restored. Authorized as the workspace OWNER/ADMIN (the restorer) - "
                    + "bypasses per-project membership (plan §10.3, blocking issue #3).")
    public WorkspaceDocumentRagContextResponse listWorkspaceDocumentRagContext(
            @PathVariable("workspaceId") UUID workspaceId) {
        return projectDocumentApplicationService.listWorkspaceDocumentRagContext(workspaceId);
    }
}
