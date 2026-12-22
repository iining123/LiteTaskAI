package com.litetask.infra.application.file;

import com.litetask.infra.domain.file.FileCategory;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Builds object-storage keys following the project's key规范:
 * <pre>
 * attachments/{workspaceId}/{projectId}/{issueId}/{fileId}-{filename}
 * rag-documents/{workspaceId}/{projectId}/{documentId}/{filename}
 * avatars/users/{userId}/{fileId}-{filename}
 * icons/workspaces/{workspaceId}/{fileId}-{filename}
 * icons/projects/{projectId}/{fileId}-{filename}
 * temp/{userId}/{uploadId}/{filename}
 * </pre>
 * Keys are derived from the category plus the upload context, so an object's location is predictable
 * and self-describing. Missing context ids use the {@code unbound} placeholder segment.
 */
@Component
public class ObjectKeyFactory {

    private static final String UNBOUND = "unbound";

    /** Generic key for a category, used when only the file id + filename are known. */
    public String key(FileCategory category, UUID fileId, String filename) {
        return prefix(category) + "/" + fileId + "-" + safe(filename);
    }

    /** Attachment bound to an issue (issueId may be {@code null} for a generic attachment upload). */
    public String attachmentKey(UUID workspaceId, UUID projectId, UUID issueId, UUID fileId, String filename) {
        return FileCategory.ATTACHMENT.getBucketLogical() + "/"
                + seg(workspaceId) + "/" + seg(projectId) + "/" + seg(issueId) + "/"
                + fileId + "-" + safe(filename);
    }

    /** Project-document key scoped by workspace, project and document id. */
    public String projectDocumentKey(UUID workspaceId, UUID projectId, UUID documentId, String filename) {
        return FileCategory.PROJECT_DOCUMENT.getBucketLogical() + "/"
                + seg(workspaceId) + "/" + seg(projectId) + "/" + documentId + "/"
                + safe(filename);
    }

    /** Avatar key scoped under the user. */
    public String avatarKey(UUID userId, UUID fileId, String filename) {
        return FileCategory.AVATAR.getBucketLogical() + "/users/" + seg(userId) + "/" + fileId + "-" + safe(filename);
    }

    /** Workspace icon key scoped under the workspace. */
    public String workspaceIconKey(UUID workspaceId, UUID fileId, String filename) {
        return FileCategory.ICON.getBucketLogical() + "/workspaces/" + seg(workspaceId) + "/" + fileId + "-" + safe(filename);
    }

    /** Project icon key scoped under the project. */
    public String projectIconKey(UUID projectId, UUID fileId, String filename) {
        return FileCategory.ICON.getBucketLogical() + "/projects/" + seg(projectId) + "/" + fileId + "-" + safe(filename);
    }

    /** Temporary-upload key scoped by user and upload id. */
    public String tempKey(UUID userId, UUID uploadId, String filename) {
        return FileCategory.TEMP.getBucketLogical() + "/" + seg(userId) + "/" + uploadId + "/" + safe(filename);
    }

    private String prefix(FileCategory category) {
        return switch (category) {
            case ATTACHMENT -> FileCategory.ATTACHMENT.getBucketLogical() + "/" + UNBOUND;
            case PROJECT_DOCUMENT -> FileCategory.PROJECT_DOCUMENT.getBucketLogical() + "/" + UNBOUND;
            case AVATAR -> FileCategory.AVATAR.getBucketLogical() + "/users/" + UNBOUND;
            case ICON -> FileCategory.ICON.getBucketLogical() + "/misc";
            case TEMP -> FileCategory.TEMP.getBucketLogical();
        };
    }

    private String seg(UUID id) {
        return id != null ? id.toString() : UNBOUND;
    }

    /** Defensive: the filename is already sanitized by {@link FileValidationService}, but ensure no '/'. */
    private String safe(String filename) {
        if (filename == null || filename.isBlank()) {
            return "file";
        }
        return filename.replace('/', '_');
    }
}
