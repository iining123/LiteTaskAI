package com.litetask.infra.domain.file;

import lombok.Getter;

/**
 * Logical file category. Drives bucket selection, object-key layout and validation rules
 * (size / MIME) — see {@code FileValidationService}.
 */
@Getter
public enum FileCategory {
    /** Issue / Comment attachment — private, downloaded through infra-service after auth. */
    ATTACHMENT("attachments"),
    /** Project document indexed for RAG — private, only RAG indexing + authorized download. */
    PROJECT_DOCUMENT("rag-documents"),
    /** User avatar — short-lived presigned URL. */
    AVATAR("avatars"),
    /** Workspace / project icon — short-lived presigned URL. */
    ICON("icons"),
    /** Transient upload, periodically cleaned. */
    TEMP("temp");

    /** Logical bucket name, resolved to a physical bucket via {@code StorageProperties.resolveBucket}. */
    private final String bucketLogical;

    FileCategory(String bucketLogical) {
        this.bucketLogical = bucketLogical;
    }

    public static FileCategory fromString(String value) {
        if (value == null) {
            return null;
        }
        return FileCategory.valueOf(value.trim().toUpperCase());
    }
}
