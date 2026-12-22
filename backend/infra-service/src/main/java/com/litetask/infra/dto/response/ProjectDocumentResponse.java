package com.litetask.infra.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A document stored in a project: its identity, title, indexing status, and the underlying file
 * asset that holds the bytes.
 *
 * <p>Returned by the project document endpoints of {@code ProjectDocumentController}: upload
 * ({@code POST /api/v1/projects/{projectId}/documents}), list
 * ({@code GET /api/v1/projects/{projectId}/documents}), and restore
 * ({@code POST /api/v1/projects/{projectId}/documents/{documentId}/restore}).
 */
@Schema(description = "ProjectDocumentResponse")
public record ProjectDocumentResponse(
        UUID documentId,
        UUID projectId,
        String title,
        String status,
        FileAssetResponse file,
        UUID uploadedBy,
        LocalDateTime uploadedAt
) {}
