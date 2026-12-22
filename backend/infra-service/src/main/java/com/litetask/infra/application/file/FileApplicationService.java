package com.litetask.infra.application.file;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.file.FileValidationService.ValidatedFile;
import com.litetask.infra.application.file.PersistFileAssetService.PersistedUpload;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.domain.file.FileBindingEntity;
import com.litetask.infra.domain.file.FileBindingType;
import com.litetask.infra.domain.file.FileCategory;
import com.litetask.infra.domain.file.ProjectDocumentEntity;
import com.litetask.infra.domain.permission.CorePermissionClient;
import com.litetask.infra.dto.event.IssueAttachmentEventPayload;
import com.litetask.infra.dto.event.RagDocumentDeletePayload;
import com.litetask.infra.dto.event.RagDocumentEventPayload;
import com.litetask.infra.dto.response.FileAssetResponse;
import com.litetask.infra.dto.response.TrashItemResponse;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Application service orchestrating the file upload and lifecycle pipeline.
 *
 * <p>Upload flows validate the multipart payload ({@link FileValidationService}), build a storage
 * key ({@link ObjectKeyFactory}), write the object to object storage
 * ({@link ObjectStorageService}) and persist metadata ({@link PersistFileAssetService}), deleting
 * the now-orphaned object when persistence or event publishing fails. Also provides
 * permission-aware download ({@link FileAccessService}), metadata reads, and the
 * delete/restore/trash lifecycle for the generic File API.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileApplicationService {

    private final FileValidationService fileValidationService;
    private final ObjectKeyFactory objectKeyFactory;
    private final PersistFileAssetService persistFileAssetService;
    private final ObjectStorageService objectStorageService;
    private final StorageProperties storageProperties;
    private final FileAssetMapper fileAssetMapper;
    private final FileBindingMapper fileBindingMapper;
    private final ProjectDocumentMapper projectDocumentMapper;
    private final CorePermissionClient permissionClient;
    private final FileAccessService fileAccessService;
    private final FileEventPublisher fileEventPublisher;
    private final RetentionClock retentionClock;

    /**
     * Validates and uploads a generic file scoped to a workspace/project and persists its
     * metadata.
     *
     * <p>The uploader must be a project member when both {@code workspaceId} and {@code projectId}
     * are given. On metadata-persistence failure the written S3 object is deleted (rollback).
     *
     * @param file the multipart upload payload
     * @param workspaceId owning workspace, or {@code null}
     * @param projectId owning project, or {@code null}
     * @param category the {@link FileCategory} governing size/MIME/extension rules
     * @return the created file asset metadata
     * @throws BizException on permission, validation, storage, or persistence failure
     */
    public FileAssetResponse upload(MultipartFile file, UUID workspaceId, UUID projectId, FileCategory category) {
        UUID uploaderId = UserContextHolder.get().getUserId();
        
        if (workspaceId != null && projectId != null) {
            if (!permissionClient.isProjectMember(projectId, uploaderId)) {
                throw new BizException(InfraErrorCode.FORBIDDEN, "Not a member of this project");
            }
        }
        
        ValidatedFile vf = fileValidationService.validate(file, category);
        
        String logicalBucket = category.getBucketLogical();
        String physicalBucket = storageProperties.resolveBucket(logicalBucket);
        
        UUID fileId = UUID.randomUUID();
        String objectKey = objectKeyFactory.key(category, fileId, vf.filename());

        log.debug("Uploading file {} to bucket {} key {}", vf.filename(), physicalBucket, objectKey);
        
        try {
            objectStorageService.putObject(physicalBucket, objectKey, new ByteArrayInputStream(vf.content()), vf.size(), vf.contentType());
        } catch (Exception e) {
            log.error("Failed to upload to S3", e);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to upload file to storage");
        }
        
        try {
            PersistedUpload persisted = persistFileAssetService.persistStandaloneAsset(
                    workspaceId, projectId, uploaderId, physicalBucket, objectKey, vf, category);
            return toResponse(persisted.asset());
        } catch (Exception e) {
            log.error("Failed to persist file metadata, rolling back S3 object {}", objectKey, e);
            try {
                objectStorageService.deleteObject(physicalBucket, objectKey);
            } catch (Exception ex) {
                log.error("Failed to rollback S3 object {}", objectKey, ex);
            }
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to save file metadata");
        }
    }

    /**
     * Validates and uploads a file as an issue attachment, binding it to the issue and publishing
     * the {@code file.issue_attachment.created} counter-sync event in the persist transaction.
     *
     * @param file the multipart upload payload
     * @param workspaceId owning workspace, or {@code null}
     * @param projectId owning project, or {@code null}
     * @param issueId the issue the attachment is bound to
     * @return the created file asset metadata
     * @throws BizException on permission, validation, storage, or persistence failure
     */
    public FileAssetResponse uploadIssueAttachment(MultipartFile file, UUID workspaceId, UUID projectId, UUID issueId) {
        UUID uploaderId = UserContextHolder.get().getUserId();
        
        if (!permissionClient.canAccessIssue(issueId, uploaderId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "No permission to access this issue");
        }
        
        FileCategory category = FileCategory.ATTACHMENT;
        ValidatedFile vf = fileValidationService.validate(file, category);
        
        String logicalBucket = category.getBucketLogical();
        String physicalBucket = storageProperties.resolveBucket(logicalBucket);
        
        UUID fileId = UUID.randomUUID();
        String objectKey = objectKeyFactory.attachmentKey(workspaceId, projectId, issueId, fileId, vf.filename());

        log.debug("Uploading issue attachment {} to bucket {} key {}", vf.filename(), physicalBucket, objectKey);
        
        try {
            objectStorageService.putObject(physicalBucket, objectKey, new ByteArrayInputStream(vf.content()), vf.size(), vf.contentType());
        } catch (Exception e) {
            log.error("Failed to upload attachment to S3", e);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to upload attachment to storage");
        }
        
        try {
            PersistedUpload persisted = persistFileAssetService.persistIssueAttachment(
                    workspaceId, projectId, issueId, uploaderId, physicalBucket, objectKey, vf);
            return toResponse(persisted.asset());
        } catch (Exception e) {
            log.error("Failed to persist attachment metadata, rolling back S3 object {}", objectKey, e);
            try {
                objectStorageService.deleteObject(physicalBucket, objectKey);
            } catch (Exception ex) {
                log.error("Failed to rollback S3 object {}", objectKey, ex);
            }
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to save attachment metadata");
        }
    }

    /**
     * Lists the live (non-deleted) attachments bound to an issue, authorizing the caller against
     * the issue first.
     *
     * @param issueId the issue id
     * @return one file-asset metadata entry per live attachment binding
     * @throws BizException if the caller has no access to the issue
     */
    public List<FileAssetResponse> listIssueAttachments(UUID issueId) {
        UUID uploaderId = UserContextHolder.get().getUserId();
        if (!permissionClient.canAccessIssue(issueId, uploaderId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "No permission to access this issue");
        }

        List<FileBindingEntity> bindings = fileBindingMapper.selectList(
                Wrappers.<FileBindingEntity>lambdaQuery()
                        .eq(FileBindingEntity::getTargetId, issueId)
                        .eq(FileBindingEntity::getTargetType, FileBindingType.ISSUE_ATTACHMENT.name())
                        .eq(FileBindingEntity::getDeleted, false)
        );

        return bindings.stream()
                .map(b -> fileAssetMapper.selectById(b.getFileId()))
                .filter(a -> a != null && !a.getDeleted())
                .map(this::toResponse)
                .toList();
    }

    /**
     * Validates and uploads the caller's avatar image.
     *
     * @param file the multipart image payload
     * @return the created avatar file-asset metadata
     * @throws BizException on validation, storage, or persistence failure
     */
    public FileAssetResponse uploadAvatar(MultipartFile file) {
        UUID userId = UserContextHolder.get().getUserId();
        FileCategory category = FileCategory.AVATAR;
        ValidatedFile vf = fileValidationService.validate(file, category);
        
        String bucket = storageProperties.resolveBucket(category.getBucketLogical());
        UUID fileId = UUID.randomUUID();
        String objectKey = objectKeyFactory.avatarKey(userId, fileId, vf.filename());

        try {
            objectStorageService.putObject(bucket, objectKey, new ByteArrayInputStream(vf.content()), vf.size(), vf.contentType());
        } catch (Exception e) {
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to upload avatar");
        }
        
        try {
            PersistedUpload persisted = persistFileAssetService.persistAvatar(userId, bucket, objectKey, vf);
            return toResponse(persisted.asset());
        } catch (Exception e) {
            objectStorageService.deleteObject(bucket, objectKey);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to save avatar metadata");
        }
    }

    /**
     * Validates and uploads a workspace or project icon. The permission check is intentionally
     * minimal (MVP) — access is expected to be vetted by the core-service proxy.
     *
     * @param file the multipart image payload
     * @param targetId the workspace or project id the icon belongs to
     * @param isWorkspace {@code true} for a workspace icon, {@code false} for a project icon
     * @return the created icon file-asset metadata
     * @throws BizException on validation, storage, or persistence failure
     */
    public FileAssetResponse uploadIcon(MultipartFile file, UUID targetId, boolean isWorkspace) {
        UUID uploaderId = UserContextHolder.get().getUserId();
        // MVP: simplify permission check for icons, assume allowed or checked at core-service proxy.
        
        FileCategory category = FileCategory.ICON;
        ValidatedFile vf = fileValidationService.validate(file, category);
        
        String bucket = storageProperties.resolveBucket(category.getBucketLogical());
        UUID fileId = UUID.randomUUID();
        String objectKey = isWorkspace ? 
                objectKeyFactory.workspaceIconKey(targetId, fileId, vf.filename()) :
                objectKeyFactory.projectIconKey(targetId, fileId, vf.filename());

        try {
            objectStorageService.putObject(bucket, objectKey, new ByteArrayInputStream(vf.content()), vf.size(), vf.contentType());
        } catch (Exception e) {
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to upload icon");
        }
        
        try {
            PersistedUpload persisted = persistFileAssetService.persistIcon(targetId, uploaderId, bucket, objectKey, vf);
            return toResponse(persisted.asset());
        } catch (Exception e) {
            objectStorageService.deleteObject(bucket, objectKey);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to save icon metadata");
        }
    }

    /**
     * Returns metadata for a file after re-checking download access
     * ({@link FileAccessService#checkAccess}).
     *
     * @param fileId the file asset id
     * @return the file asset metadata
     * @throws BizException if the file is missing/deleted or the caller lacks access
     */
    public FileAssetResponse getFileMetadata(UUID fileId) {
        FileAssetEntity asset = fileAssetMapper.selectById(fileId);
        if (asset == null || asset.getDeleted()) {
            throw new BizException(InfraErrorCode.FILE_NOT_FOUND, "File not found");
        }
        UUID currentUserId = UserContextHolder.get().getUserId();
        fileAccessService.checkAccess(asset, currentUserId);
        return toResponse(asset);
    }

    /**
     * Soft-deletes a file's metadata (asset + binding(s)) with the recoverable-delete lifecycle
     * fields, retaining the S3 object for the 30-day restore window.
     *
     * <p>Does NOT call {@code objectStorageService.deleteObject} - the object is kept until the
     * future ObjectCleanupJob purges it after {@code purge_after}. If the file is an ISSUE_ATTACHMENT,
     * the {@code file.issue_attachment.deleted} counter-sync event is published in the same
     * transaction (an MQ failure rolls back the soft-delete so the counter never desynchronizes).
     * Idempotent: a repeat delete is a no-op (does not refresh {@code deleted_at} or extend
     * {@code purge_after}).
     */
    @Transactional
    public void deleteFile(UUID fileId) {
        FileAssetEntity asset = fileAssetMapper.selectById(fileId);
        if (asset == null || Boolean.TRUE.equals(asset.getDeleted())) {
            return;
        }

        UUID currentUserId = UserContextHolder.get().getUserId();
        requireFileManagePermission(asset, currentUserId);

        // Resolve the ISSUE_ATTACHMENT binding BEFORE soft-deleting, so the deleted event can carry
        // its issueId. (After softDeleteByFileId the binding row is soft-deleted.)
        FileBindingEntity issueAttachmentBinding = fileBindingMapper.selectList(
                Wrappers.<FileBindingEntity>lambdaQuery()
                        .eq(FileBindingEntity::getFileId, fileId)
                        .eq(FileBindingEntity::getTargetType, FileBindingType.ISSUE_ATTACHMENT.name())
                        .eq(FileBindingEntity::getDeleted, false)
        ).stream().findFirst().orElse(null);

        // A PROJECT_DOCUMENT-bound file backs a project_documents row. The generic File API must
        // recognize that binding (plan §9.1) and soft-delete the document too - otherwise an active
        // document row is left pointing at a deleted file_asset (aggregate break). Resolve it before
        // soft-deleting; it is looked up by file_asset_id so it is found regardless of binding state.
        ProjectDocumentEntity document = projectDocumentMapper.selectByFileAssetId(fileId);
        boolean deleteDocument = document != null && !Boolean.TRUE.equals(document.getDeleted());

        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();

        // Asset + binding(s) (+ document) share one lifecycle window, written in this one transaction.
        // No S3 delete - the object is retained for the 30-day window; ObjectCleanupExpiryScanner
        // enqueues a cleanup task once purge_after elapses and ObjectCleanupJob purges it.
        fileAssetMapper.softDeleteById(fileId, currentUserId, deletedAt, purgeAfter, updatedAt);
        fileBindingMapper.softDeleteByFileId(fileId, currentUserId, deletedAt, purgeAfter, updatedAt);
        if (deleteDocument) {
            projectDocumentMapper.softDeleteById(document.getId(), currentUserId, deletedAt, purgeAfter, updatedAt);
        }

        if (issueAttachmentBinding != null) {
            fileEventPublisher.publishIssueAttachmentDeleted(
                    new IssueAttachmentEventPayload(issueAttachmentBinding.getTargetId(), fileId, currentUserId));
        }
        if (deleteDocument) {
            // Drop the document's RAG vectors, mirroring ProjectDocumentApplicationService.deleteDocument.
            fileEventPublisher.publishRagDocumentDelete(
                    new RagDocumentDeletePayload(document.getId(), document.getWorkspaceId(),
                            document.getProjectId(), currentUserId));
        }
    }

    /**
     * Restores a soft-deleted file within its 30-day window.
     *
     * <p>Checks the S3 object still exists (HeadObject) BEFORE reviving the metadata - a restore
     * that points at a missing object would create an un-downloadable shell row, so it is refused
     * with {@code STORAGE_OBJECT_MISSING} and the row stays soft-deleted. Restoring an
     * ISSUE_ATTACHMENT re-publishes {@code file.issue_attachment.created} so core-service can
     * re-increment {@code attachment_count}.
     */
    @Transactional
    public FileAssetResponse restoreFile(UUID fileId) {
        FileAssetEntity asset = fileAssetMapper.selectDeletedByIdForUpdate(fileId);
        if (asset == null) {
            throw new BizException(InfraErrorCode.FILE_NOT_FOUND, "File not found in trash");
        }

        UUID currentUserId = UserContextHolder.get().getUserId();
        requireFileManagePermission(asset, currentUserId);

        if (!retentionClock.isRestorable(asset.getPurgeAfter())) {
            throw new BizException(InfraErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        if (!objectStorageService.objectExists(asset.getBucket(), asset.getObjectKey())) {
            throw new BizException(InfraErrorCode.STORAGE_OBJECT_MISSING,
                    "Object " + asset.getBucket() + "/" + asset.getObjectKey() + " is missing; cannot restore");
        }

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = fileAssetMapper.restoreById(fileId, now, updatedAt);
        if (restored == 0) {
            // Race: the deadline elapsed between the check and the write.
            throw new BizException(InfraErrorCode.RESOURCE_RESTORE_EXPIRED);
        }
        fileBindingMapper.restoreByFileId(fileId, now, updatedAt);

        // A PROJECT_DOCUMENT-bound file backs a project_documents row that was soft-deleted with the
        // asset (same purge_after window). Restore it too and re-publish rag.document.index so
        // ai-service re-indexes the document - mirrors ProjectDocumentApplicationService.restoreDocument.
        // Without this the generic File API would leave a soft-deleted document pointing at a restored
        // file (the symmetric aggregate break to deleteFile).
        ProjectDocumentEntity document = projectDocumentMapper.selectByFileAssetId(fileId);
        if (document != null && Boolean.TRUE.equals(document.getDeleted())) {
            projectDocumentMapper.restoreById(document.getId(), now, updatedAt);
            fileEventPublisher.publishRagDocumentIndex(new RagDocumentEventPayload(
                    document.getId(), fileId, document.getWorkspaceId(), document.getProjectId(),
                    document.getTitle(), document.getBucket(), document.getObjectKey(),
                    asset.getContentType(),
                    asset.getSizeBytes() == null ? 0L : asset.getSizeBytes(),
                    asset.getSha256(), currentUserId));
        }

        // The ISSUE_ATTACHMENT binding is restored (deleted=false) so the @TableLogic read finds it
        // again; re-publish the counter-sync event.
        fileBindingMapper.selectList(
                Wrappers.<FileBindingEntity>lambdaQuery()
                        .eq(FileBindingEntity::getFileId, fileId)
                        .eq(FileBindingEntity::getTargetType, FileBindingType.ISSUE_ATTACHMENT.name())
        ).stream().findFirst().ifPresent(binding -> fileEventPublisher.publishIssueAttachmentCreated(
                new IssueAttachmentEventPayload(binding.getTargetId(), fileId, currentUserId)));

        return toResponse(asset);
    }

    /**
     * Lists the soft-deleted file assets of one project (the trash list). Plan §2.6 (blocking issue
     * #5): the uploader OR a Project admin may view; a regular member sees only their OWN uploads
     * (not other members' deleted files). The project must be active ({@code isProjectAdmin} /
     * {@code isProjectMember} fail-closed on a deleted parent). {@code restorable} is time-based here;
     * the restore endpoint re-checks object existence and parent validity.
     */
    @Transactional(readOnly = true)
    public PageResult<TrashItemResponse> listFileTrash(UUID projectId, UUID workspaceId, int page, int size) {
        if (projectId == null) {
            throw new BizException(InfraErrorCode.BAD_REQUEST, "projectId is required");
        }
        UUID userId = UserContextHolder.get().getUserId();
        boolean isProjectAdmin = permissionClient.isProjectAdmin(projectId, userId);
        boolean isMember = permissionClient.isProjectMember(projectId, userId);
        // Blocking issue #4: a Workspace OWNER/ADMIN who is NOT a project member may also view the
        // trash (plan §2.6: "上传者或对应 Workspace/Project 管理员"). isWorkspaceAdmin fail-closes on a
        // deleted parent. workspaceId is optional (the member path omits it); without it only project
        // roles are considered.
        boolean isWorkspaceAdmin = false;
        if (workspaceId != null) {
            // Verify the project actually belongs to the supplied workspace - otherwise a Workspace A
            // admin could pass workspaceId=A + projectId=Workspace-B's-project and read B's trash
            // (cross-workspace leak). Fail-closed (null) when core can't resolve the project.
            UUID actualWorkspaceId = permissionClient.getProjectWorkspaceId(projectId, userId);
            if (actualWorkspaceId == null || !actualWorkspaceId.equals(workspaceId)) {
                throw new BizException(InfraErrorCode.FORBIDDEN, "Project does not belong to this workspace");
            }
            isWorkspaceAdmin = permissionClient.isWorkspaceAdmin(workspaceId, userId);
        }
        if (!isProjectAdmin && !isMember && !isWorkspaceAdmin) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not a member of this project");
        }
        // An admin (project or workspace) sees every deleted file in the project; a regular member
        // sees only the ones they uploaded - so a member no longer sees other members' deleted files.
        UUID uploaderFilter = (isProjectAdmin || isWorkspaceAdmin) ? null : userId;

        Page<FileAssetEntity> pageParam = new Page<>(page, size);
        IPage<FileAssetEntity> trashPage = fileAssetMapper.selectTrashByProjectPage(pageParam, projectId, uploaderFilter);

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(a -> {
            long remainingSeconds = a.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, a.getPurgeAfter()).toSeconds());
            boolean restorable = a.getPurgeAfter() != null && retentionClock.isRestorable(a.getPurgeAfter());
            return new TrashItemResponse(
                    "FILE",
                    a.getId(),
                    a.getOriginalFilename(),
                    a.getWorkspaceId(),
                    a.getProjectId(),
                    a.getDeletedBy(),
                    a.getDeletedAt(),
                    a.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    /**
     * File trash/restore authorization (plan §2.6, blocking issue #5): the uploader, OR a Workspace
     * OWNER/ADMIN, OR a Project PROJECT_ADMIN. A regular project member must NOT be able to
     * trash/restore another member's file. The admin checks fail-closed (return false) when the
     * parent project/workspace is soft-deleted - Core's {@code getProjectRoleInternal} /
     * {@code getWorkspaceRoleInternal} resolve a deleted parent to {@code null} - so parent validity
     * is enforced implicitly for the admin path. Download (read) access stays permissive for members
     * via {@link FileAccessService#checkAccess}; this stricter check is only for the mutating
     * trash/restore operations.
     */
    private void requireFileManagePermission(FileAssetEntity asset, UUID userId) {
        // Uploader may manage, but only while the parent is still active (plan §2.6 "父级必须有效",
        // blocking review issue #4). The old form short-circuited on projectId == null without any
        // parent-validity check, letting a workspace icon be trashed/restored after the workspace was
        // soft-deleted.
        if (userId.equals(asset.getUploadedBy())) {
            if (asset.getProjectId() != null) {
                // Project-scoped file: isProjectMember fail-closes on a deleted project/workspace.
                if (permissionClient.isProjectMember(asset.getProjectId(), userId)) {
                    return;
                }
            } else if (asset.getWorkspaceId() != null) {
                // Workspace-scoped file (e.g. icon) with no project: require the uploader to be a
                // workspace admin AND the workspace active (isWorkspaceAdmin fail-closes on a deleted
                // workspace). Stricter than "uploader + parent valid", but avoids a new pure-validity
                // endpoint for this icon/avatar edge (not the plan §2.6 "文件" scope).
                if (permissionClient.isWorkspaceAdmin(asset.getWorkspaceId(), userId)) {
                    return;
                }
            } else {
                // Avatar / standalone file with no parent: nothing to validate.
                return;
            }
        }
        if (asset.getProjectId() != null && permissionClient.isProjectAdmin(asset.getProjectId(), userId)) {
            return;
        }
        if (asset.getWorkspaceId() != null && permissionClient.isWorkspaceAdmin(asset.getWorkspaceId(), userId)) {
            return;
        }
        throw new BizException(InfraErrorCode.FORBIDDEN, "No permission to manage this file");
    }

    private FileAssetResponse toResponse(FileAssetEntity asset) {
        return new FileAssetResponse(
                asset.getId(),
                asset.getOriginalFilename(),
                asset.getContentType(),
                asset.getSizeBytes(),
                asset.getSha256(),
                asset.getCategory(),
                asset.getUploadedBy(),
                asset.getCreatedAt()
        );
    }
}
