package com.litetask.infra.controller;

import com.litetask.common.web.response.ApiResponse;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.file.DownloadResult;
import com.litetask.infra.application.file.DownloadResult.PresignedDownload;
import com.litetask.infra.application.file.DownloadResult.StreamDownload;
import com.litetask.infra.application.file.FileAccessService;
import com.litetask.infra.application.file.FileApplicationService;
import com.litetask.infra.domain.file.FileCategory;
import com.litetask.infra.dto.response.FileAssetResponse;
import com.litetask.infra.dto.response.TrashItemResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Generic file endpoints under {@code /api/v1/files}, covering upload, metadata, download, and
 * soft-delete.
 *
 * <ul>
 *   <li>{@code POST /api/v1/files/upload} — uploads a file with optional workspace/project scope
 *       and category (defaults to {@code TEMP}).</li>
 *   <li>{@code POST /api/v1/files/avatars} and {@code POST /api/v1/files/icons} — avatar and
 *       workspace/project icon uploads.</li>
 *   <li>{@code GET /api/v1/files/{fileId}} — file metadata.</li>
 *   <li>{@code GET /api/v1/files/{fileId}/download} — streams the file through infra-service
 *       ({@code ?disposition=inline} to view images, PDF and text in the browser); files over 5 MB
 *       redirect to a presigned URL only when the object store is publicly reachable.</li>
 *   <li>{@code DELETE /api/v1/files/{fileId}} — soft-delete; the S3 object is retained for
 *       30 days.</li>
 *   <li>{@code POST /api/v1/files/{fileId}/restore} and {@code GET /api/v1/files/trash} — trash
 *       restore and listing.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/files")
@RequiredArgsConstructor
@Tag(name = "Infra - Files", description = "File upload, metadata, download, and deletion")
public class FileController {

    private final FileApplicationService fileApplicationService;
    private final FileAccessService fileAccessService;

    @PostMapping("/upload")
    @Operation(summary = "Upload a file")
    public ApiResponse<FileAssetResponse> uploadFile(
            @Parameter(description = "File content") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Workspace id") @RequestParam(value = "workspaceId", required = false) UUID workspaceId,
            @Parameter(description = "Project id") @RequestParam(value = "projectId", required = false) UUID projectId,
            @Parameter(description = "File category") @RequestParam(value = "category", defaultValue = "TEMP") String categoryStr) {
        
        FileCategory category = FileCategory.fromString(categoryStr);
        if (category == null) {
            category = FileCategory.TEMP;
        }
        
        FileAssetResponse response = fileApplicationService.upload(file, workspaceId, projectId, category);
        return ApiResponse.success(response);
    }

    @PostMapping("/avatars")
    @Operation(summary = "Upload avatar")
    public ApiResponse<FileAssetResponse> uploadAvatar(@Parameter(description = "Avatar file") @RequestParam("file") MultipartFile file) {
        return ApiResponse.success(fileApplicationService.uploadAvatar(file));
    }

    @PostMapping("/icons")
    @Operation(summary = "Upload workspace or project icon")
    public ApiResponse<FileAssetResponse> uploadIcon(
            @Parameter(description = "Icon file") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Workspace or project id") @RequestParam("targetId") UUID targetId,
            @Parameter(description = "true for workspace icon, false for project icon") @RequestParam("isWorkspace") boolean isWorkspace) {
        return ApiResponse.success(fileApplicationService.uploadIcon(file, targetId, isWorkspace));
    }

    @GetMapping("/{fileId}")
    @Operation(summary = "Get file metadata")
    public ApiResponse<FileAssetResponse> getFileMetadata(@Parameter(description = "File id") @PathVariable UUID fileId) {
        return ApiResponse.success(fileApplicationService.getFileMetadata(fileId));
    }

    /**
     * Content types a browser may render in place. Anything else (HTML, SVG, scripts, Office files)
     * is always sent as an attachment so a stored file can never run as a page on this origin.
     */
    private static final Set<String> INLINE_SAFE_TYPES = Set.of(
            "image/png", "image/jpeg", "image/webp", "image/gif",
            "application/pdf", "text/plain", "text/markdown");

    @GetMapping("/{fileId}/download")
    @Operation(summary = "Download or view a file",
            description = "Streams the file. With disposition=inline, images, PDF and plain text are "
                    + "sent for display in the browser (other types still download). Files over 5 MB "
                    + "redirect to a presigned object-store URL only for attachment downloads and only "
                    + "when litetask.storage.s3.public-endpoint is configured (or on AWS S3).")
    public ResponseEntity<?> downloadFile(
            @Parameter(description = "File id") @PathVariable UUID fileId,
            @Parameter(description = "attachment (default) to download, inline to view in the browser")
            @RequestParam(value = "disposition", defaultValue = "attachment") String disposition) {
        UUID userId = com.litetask.common.security.UserContextHolder.get().getUserId();
        boolean inlineRequested = "inline".equalsIgnoreCase(disposition.trim());

        // A presigned redirect cannot carry our inline headers, so viewing always streams.
        DownloadResult result = fileAccessService.download(fileId, userId, !inlineRequested);

        if (result instanceof PresignedDownload pd) {
            return ResponseEntity.status(HttpStatus.FOUND)
                    .location(pd.uri())
                    .build();
        } else if (result instanceof StreamDownload sd) {
            MediaType mediaType = parseMediaTypeOrOctetStream(sd.contentType());
            String baseType = mediaType.getType() + "/" + mediaType.getSubtype();
            boolean inline = inlineRequested && INLINE_SAFE_TYPES.contains(baseType.toLowerCase(Locale.ROOT));
            if (inline && "text".equals(mediaType.getType())) {
                // Render Markdown as plain text and pin the charset so non-ASCII text displays.
                mediaType = new MediaType("text", "plain", StandardCharsets.UTF_8);
            }
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .contentLength(sd.size())
                    .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(inline, sd.filename()))
                    .header("X-Content-Type-Options", "nosniff")
                    .body(new InputStreamResource(sd.stream()));
        }

        return ResponseEntity.internalServerError().build();
    }

    private static MediaType parseMediaTypeOrOctetStream(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        try {
            return MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException e) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    /**
     * Builds a Content-Disposition header with an ASCII fallback name and the RFC 5987 UTF-8 name.
     * The fallback drops quotes, backslashes, control and non-ASCII characters, which would
     * otherwise break the header (non-ASCII file names used to be written into it raw).
     */
    static String contentDisposition(boolean inline, String filename) {
        String name = (filename == null || filename.isBlank()) ? "file" : filename;
        String asciiFallback = name.replaceAll("[^\\x20-\\x7E]|[\"\\\\]", "_");
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return (inline ? "inline" : "attachment")
                + "; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encoded;
    }

    @DeleteMapping("/{fileId}")
    @Operation(summary = "Delete file", description = "Soft-deletes the file metadata (asset + "
            + "bindings); the S3 object is retained for 30 days and the file disappears from normal "
            + "metadata/download APIs immediately. Repeat deletes are idempotent.")
    public ApiResponse<Void> deleteFile(@Parameter(description = "File id") @PathVariable UUID fileId) {
        fileApplicationService.deleteFile(fileId);
        return ApiResponse.success(null);
    }

    @PostMapping("/{fileId}/restore")
    @Operation(summary = "Restore a soft-deleted file",
            description = "Restores a file from the trash. Confirms the S3 object still exists "
                    + "(HeadObject) before reviving the metadata; refuses with STORAGE_OBJECT_MISSING "
                    + "if it is gone. Restoring an issue attachment re-publishes "
                    + "file.issue_attachment.created so core re-increments attachment_count.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "Caller is not the uploader or a Workspace/Project admin"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "File not found in trash"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "Parent project/workspace deleted, or the S3 object is missing"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public ApiResponse<FileAssetResponse> restoreFile(@Parameter(description = "File id") @PathVariable UUID fileId) {
        return ApiResponse.success(fileApplicationService.restoreFile(fileId));
    }

    @GetMapping("/trash")
    @Operation(summary = "List soft-deleted files (trash)",
            description = "Returns the project's recoverable soft-deleted file assets, newest-deleted "
                    + "first. A Project member/admin OR a Workspace OWNER/ADMIN (passing workspaceId) "
                    + "may view; a regular member sees only their own uploads.")
    public ApiResponse<PageResult<TrashItemResponse>> listFileTrash(
            @Parameter(description = "Project id (required)") @RequestParam("projectId") UUID projectId,
            @Parameter(description = "Workspace id (optional; a Workspace OWNER/ADMIN who is not a project member passes this to authorize)") @RequestParam(value = "workspaceId", required = false) UUID workspaceId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {
        return ApiResponse.success(fileApplicationService.listFileTrash(projectId, workspaceId, page, size));
    }
}
