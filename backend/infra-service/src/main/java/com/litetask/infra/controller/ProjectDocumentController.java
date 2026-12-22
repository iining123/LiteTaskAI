package com.litetask.infra.controller;

import com.litetask.common.web.response.ApiResponse;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.document.ProjectDocumentApplicationService;
import com.litetask.infra.dto.response.ProjectDocumentRagContextResponse;
import com.litetask.infra.dto.response.ProjectDocumentResponse;
import com.litetask.infra.dto.response.TrashItemResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

/**
 * Project-document endpoints under {@code /api/v1/projects/{projectId}/documents}. Documents are
 * uploaded for RAG indexing and support soft-delete/restore with 30-day S3 retention.
 *
 * <ul>
 *   <li>{@code POST /api/v1/projects/{projectId}/documents} — uploads a project document (caller
 *       must be a project member) and publishes {@code rag.document.index} for ai-service.</li>
 *   <li>{@code GET /api/v1/projects/{projectId}/documents} — paginated listing, newest first.</li>
 *   <li>{@code GET /api/v1/projects/{projectId}/documents/rag-context} — storage context for every
 *       project document so ai-service can (re)index them.</li>
 *   <li>{@code DELETE /api/v1/projects/{projectId}/documents/{documentId}} — soft-delete; publishes
 *       {@code rag.document.delete}.</li>
 *   <li>{@code POST /api/v1/projects/{projectId}/documents/{documentId}/restore} — restores a
 *       soft-deleted document and re-publishes {@code rag.document.index}.</li>
 *   <li>{@code GET /api/v1/projects/{projectId}/documents/trash} — lists recoverable soft-deleted
 *       documents.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/projects")
@RequiredArgsConstructor
@Tag(name = "Infra - Project Documents", description = "Project document upload and listing")
public class ProjectDocumentController {

    private final ProjectDocumentApplicationService projectDocumentApplicationService;

    @PostMapping("/{projectId}/documents")
    @Operation(summary = "Upload project document")
    public ApiResponse<ProjectDocumentResponse> uploadDocument(
            @Parameter(description = "Project id") @PathVariable UUID projectId,
            @Parameter(description = "Document file") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Workspace id") @RequestParam("workspaceId") UUID workspaceId,
            @Parameter(description = "Document title") @RequestParam("title") String title) {
        
        ProjectDocumentResponse response = projectDocumentApplicationService.uploadDocument(file, workspaceId, projectId, title);
        return ApiResponse.success(response);
    }

    @GetMapping("/{projectId}/documents")
    @Operation(summary = "List project documents")
    public ApiResponse<PageResult<ProjectDocumentResponse>> listDocuments(
            @Parameter(description = "Project id") @PathVariable UUID projectId,
            @Parameter(description = "Page number starting from 1") @RequestParam(defaultValue = "1") int pageNum,
            @Parameter(description = "Page size") @RequestParam(defaultValue = "10") int pageSize) {

        PageResult<ProjectDocumentResponse> response = projectDocumentApplicationService.listDocuments(projectId, pageNum, pageSize);
        return ApiResponse.success(response);
    }

    @GetMapping("/{projectId}/documents/rag-context")
    @Operation(summary = "List project document storage context for RAG reindex",
            description = "Returns the bucket/objectKey/filename/contentType for every project "
                    + "document so ai-service can (re)index them. Project-member gated.")
    public ApiResponse<java.util.List<ProjectDocumentRagContextResponse>> listDocumentRagContext(
            @Parameter(description = "Project id") @PathVariable UUID projectId) {

        return ApiResponse.success(projectDocumentApplicationService.listDocumentRagContext(projectId));
    }

    @DeleteMapping("/{projectId}/documents/{documentId}")
    @Operation(summary = "Delete project document", description = "Soft-deletes the document, its "
            + "asset and its binding (one transaction) and publishes rag.document.delete so its RAG "
            + "vectors are removed. The S3 object is retained for 30 days; the metadata disappears "
            + "from normal listing immediately.")
    public ApiResponse<Void> deleteDocument(
            @Parameter(description = "Project id") @PathVariable UUID projectId,
            @Parameter(description = "Document id") @PathVariable UUID documentId) {

        projectDocumentApplicationService.deleteDocument(projectId, documentId);
        return ApiResponse.success(null);
    }

    @PostMapping("/{projectId}/documents/{documentId}/restore")
    @Operation(summary = "Restore a soft-deleted project document",
            description = "Restores a document from the trash. Confirms the S3 object still exists "
                    + "(HeadObject) before reviving the metadata; refuses with STORAGE_OBJECT_MISSING "
                    + "if it is gone. Re-publishes rag.document.index so ai-service re-indexes it.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "Caller is not the uploader or a Workspace/Project admin"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "Document not found in trash"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "Parent project/workspace deleted, or the S3 object is missing"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public ApiResponse<ProjectDocumentResponse> restoreDocument(
            @Parameter(description = "Project id") @PathVariable UUID projectId,
            @Parameter(description = "Document id") @PathVariable UUID documentId) {

        return ApiResponse.success(projectDocumentApplicationService.restoreDocument(projectId, documentId));
    }

    @GetMapping("/{projectId}/documents/trash")
    @Operation(summary = "List soft-deleted project documents (trash)",
            description = "Returns the project's recoverable soft-deleted documents, newest-deleted "
                    + "first. A Project member/admin OR a Workspace OWNER/ADMIN (passing workspaceId) "
                    + "may view; a regular member sees only their own uploads.")
    public ApiResponse<PageResult<TrashItemResponse>> listDocumentTrash(
            @Parameter(description = "Project id") @PathVariable UUID projectId,
            @Parameter(description = "Workspace id (optional; a Workspace OWNER/ADMIN who is not a project member passes this to authorize)") @RequestParam(value = "workspaceId", required = false) UUID workspaceId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {

        return ApiResponse.success(projectDocumentApplicationService.listDocumentTrash(projectId, workspaceId, page, size));
    }
}
