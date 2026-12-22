package com.litetask.infra.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Metadata for a file stored in object storage: identity, display info, content fingerprint, and
 * who uploaded it and when.
 *
 * <p>Returned by the file endpoints of {@code FileController} (upload, avatar/icon upload, metadata
 * lookup, restore) and by the issue attachment upload/list endpoints of {@code AttachmentController}.
 */
@Schema(description = "FileAssetResponse")
public record FileAssetResponse(
        UUID fileId,
        String filename,
        String contentType,
        long size,
        String sha256,
        String category,
        UUID uploadedBy,
        LocalDateTime uploadedAt
) {}
