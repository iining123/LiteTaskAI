package com.litetask.infra.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * An issue attachment: a file bound to an issue. Carries the binding identity
 * ({@code bindingId}, {@code issueId}) alongside the bound file's metadata
 * ({@code filename}, {@code contentType}, {@code size}, {@code uploadedBy}, {@code attachedAt}).
 */
@Schema(description = "IssueAttachmentResponse")
public record IssueAttachmentResponse(
        UUID bindingId,
        UUID fileId,
        UUID issueId,
        String filename,
        String contentType,
        long size,
        UUID uploadedBy,
        LocalDateTime attachedAt
) {}
