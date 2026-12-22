package com.litetask.infra.application.document;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.file.FileEventPublisher;
import com.litetask.infra.application.file.FileValidationService;
import com.litetask.infra.application.file.FileValidationService.ValidatedFile;
import com.litetask.infra.application.file.ObjectKeyFactory;
import com.litetask.infra.application.file.PersistFileAssetService;
import com.litetask.infra.application.file.PersistFileAssetService.PersistedUpload;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.domain.file.FileCategory;
import com.litetask.infra.domain.file.ProjectDocumentEntity;
import com.litetask.infra.domain.permission.CorePermissionClient;
import com.litetask.infra.dto.event.RagDocumentDeletePayload;
import com.litetask.infra.dto.event.RagDocumentEventPayload;
import com.litetask.infra.dto.response.FileAssetResponse;
import com.litetask.infra.dto.response.ProjectDocumentRagContextResponse;
import com.litetask.infra.dto.response.ProjectDocumentResponse;
import com.litetask.infra.dto.response.TrashItemResponse;
import com.litetask.infra.dto.response.WorkspaceDocumentRagContextResponse;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Application service for Project Document lifecycle management: upload to object storage, list,
 * RAG-index context export, soft delete / restore and trash queries.
 *
 * <p>Upload streams the validated file into object storage first, then persists the document/asset/
 * binding rows in one transaction, rolling the stored object back if persistence fails. RAG indexing
 * is triggered by {@link FileEventPublisher} publishing {@code rag.document.index} from within that
 * persist transaction; {@code deleteDocument} publishes {@code rag.document.delete} and
 * {@code restoreDocument} re-publishes {@code rag.document.index} so ai-service (re)indexes.
 *
 * <p>Deletes are soft deletes that carry the recoverable-delete lifecycle fields (30-day restore
 * window) and keep the S3 object; restore fails-closed unless the object still exists.
 *
 * <p>Entry points are permission-gated via {@link CorePermissionClient}: project membership for
 * upload/list, an uploader-or-admin rule for restore, and workspace-admin for the workspace-scope
 * RAG context (so a workspace owner can reindex a workspace without being a member of every project).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectDocumentApplicationService {

    private final FileValidationService fileValidationService;
    private final ObjectKeyFactory objectKeyFactory;
    private final PersistFileAssetService persistFileAssetService;
    private final ObjectStorageService objectStorageService;
    private final StorageProperties storageProperties;
    private final CorePermissionClient permissionClient;
    private final ProjectDocumentMapper projectDocumentMapper;
    private final FileAssetMapper fileAssetMapper;
    private final FileBindingMapper fileBindingMapper;
    private final FileEventPublisher fileEventPublisher;
    private final RetentionClock retentionClock;

    /**
     * Uploads a new Project Document: validates the file, writes the bytes to object storage under a
     * derived key, then persists the document/asset/binding rows (publishing {@code rag.document.index}
     * in the same transaction). On persistence failure the stored object is deleted as rollback. The
     * document starts with status PENDING until ai-service confirms indexing.
     *
     * @param file        the uploaded multipart file
     * @param workspaceId owning workspace
     * @param projectId   owning project (caller must be a member)
     * @param title       user-visible document title
     * @return the created document and its file asset
     * @throws BizException if the caller is not a project member, the file fails validation, or the
     *                      storage/persistence step fails
     */
    public ProjectDocumentResponse uploadDocument(MultipartFile file, UUID workspaceId, UUID projectId, String title) {
        UUID uploaderId = UserContextHolder.get().getUserId();
        
        if (!permissionClient.isProjectMember(projectId, uploaderId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not a member of this project");
        }

        FileCategory category = FileCategory.PROJECT_DOCUMENT;
        ValidatedFile vf = fileValidationService.validate(file, category);
        
        String logicalBucket = category.getBucketLogical();
        String physicalBucket = storageProperties.resolveBucket(logicalBucket);
        
        UUID documentId = UUID.randomUUID(); // Predetermine to generate key
        String objectKey = objectKeyFactory.projectDocumentKey(workspaceId, projectId, documentId, vf.filename());

        log.debug("Uploading project document {} to bucket {} key {}", vf.filename(), physicalBucket, objectKey);
        
        try {
            objectStorageService.putObject(physicalBucket, objectKey, new ByteArrayInputStream(vf.content()), vf.size(), vf.contentType());
        } catch (Exception e) {
            log.error("Failed to upload project document to S3", e);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to upload document to storage");
        }
        
        try {
            PersistedUpload persisted = persistFileAssetService.persistProjectDocument(
                    documentId, workspaceId, projectId, uploaderId, physicalBucket, objectKey, title, vf);
            return toResponse(persisted.document(), persisted.asset());
        } catch (Exception e) {
            e.printStackTrace();
            log.error("Failed to persist document metadata, rolling back S3 object {}", objectKey, e);
            try {
                objectStorageService.deleteObject(physicalBucket, objectKey);
            } catch (Exception ex) {
                log.error("Failed to rollback S3 object {}", objectKey, ex);
            }
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to save document metadata");
        }
    }

    /**
     * Paginated list of a project's non-deleted documents, newest first, each with its file asset.
     *
     * @param projectId owning project (caller must be a member)
     * @param pageNum   1-based page number
     * @param pageSize  page size
     * @return page of document DTOs ordered by createdAt descending
     * @throws BizException if the caller is not a project member
     */
    public PageResult<ProjectDocumentResponse> listDocuments(UUID projectId, int pageNum, int pageSize) {
        UUID userId = UserContextHolder.get().getUserId();
        if (!permissionClient.isProjectMember(projectId, userId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not a member of this project");
        }

        Page<ProjectDocumentEntity> page = new Page<>(pageNum, pageSize);
        Page<ProjectDocumentEntity> result = projectDocumentMapper.selectPage(page, 
                Wrappers.<ProjectDocumentEntity>lambdaQuery()
                        .eq(ProjectDocumentEntity::getProjectId, projectId)
                        .eq(ProjectDocumentEntity::getDeleted, false)
                        .orderByDesc(ProjectDocumentEntity::getCreatedAt));

        List<ProjectDocumentResponse> dtos = result.getRecords().stream().map(doc -> {
            FileAssetEntity asset = fileAssetMapper.selectById(doc.getFileAssetId());
            return toResponse(doc, asset);
        }).toList();

        return PageResult.of(dtos, pageNum, pageSize, result.getTotal());
    }

    /**
     * Lists the storage context (bucket/objectKey/filename/contentType) for every non-deleted
     * project document, so ai-service can (re)index them. Permission-gated on project membership.
     */
    public List<ProjectDocumentRagContextResponse> listDocumentRagContext(UUID projectId) {
        UUID userId = UserContextHolder.get().getUserId();
        if (!permissionClient.isProjectMember(projectId, userId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not a member of this project");
        }

        List<ProjectDocumentEntity> docs = projectDocumentMapper.selectList(
                Wrappers.<ProjectDocumentEntity>lambdaQuery()
                        .eq(ProjectDocumentEntity::getProjectId, projectId)
                        .eq(ProjectDocumentEntity::getDeleted, false)
                        .orderByDesc(ProjectDocumentEntity::getCreatedAt));

        return docs.stream().map(doc -> {
            FileAssetEntity asset = doc.getFileAssetId() == null ? null : fileAssetMapper.selectById(doc.getFileAssetId());
            return new ProjectDocumentRagContextResponse(
                    doc.getId(),
                    doc.getBucket(),
                    doc.getObjectKey(),
                    asset == null ? null : asset.getOriginalFilename(),
                    asset == null ? null : asset.getContentType());
        }).toList();
    }

    /**
     * Workspace-scope document storage context for RAG reindex (plan §10.3, blocking issue #3).
     * Returns the storage context for every non-deleted project document in the workspace, so
     * ai-service can rebuild ALL projects' Document vectors on {@code workspace.restored} in one
     * batch. Authorized as the workspace OWNER/ADMIN (the restorer) - bypasses the per-project
     * membership wall that otherwise blocks a workspace owner who is not a member of every project.
     * {@code isWorkspaceAdmin} fail-closes when the workspace is soft-deleted. Internal only (no
     * gateway route).
     */
    public WorkspaceDocumentRagContextResponse listWorkspaceDocumentRagContext(UUID workspaceId) {
        UUID userId = UserContextHolder.get().getUserId();
        if (!permissionClient.isWorkspaceAdmin(workspaceId, userId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not a workspace admin");
        }
        List<ProjectDocumentEntity> docs = projectDocumentMapper.selectList(
                Wrappers.<ProjectDocumentEntity>lambdaQuery()
                        .eq(ProjectDocumentEntity::getWorkspaceId, workspaceId)
                        .eq(ProjectDocumentEntity::getDeleted, false));
        List<WorkspaceDocumentRagContextResponse.Item> items = docs.stream().map(doc -> {
            FileAssetEntity asset = doc.getFileAssetId() == null ? null : fileAssetMapper.selectById(doc.getFileAssetId());
            return new WorkspaceDocumentRagContextResponse.Item(
                    doc.getId(),
                    doc.getProjectId(),
                    doc.getBucket(),
                    doc.getObjectKey(),
                    asset == null ? null : asset.getOriginalFilename(),
                    asset == null ? null : asset.getContentType());
        }).toList();
        return new WorkspaceDocumentRagContextResponse(items);
    }

    /**
     * Soft-deletes a project document and its asset + binding with the recoverable-delete lifecycle
     * fields (one transaction), publishing {@code rag.document.delete} so ai-service can drop its
     * chunks. The S3 object is RETAINED for the 30-day restore window - this method does NOT call
     * {@code objectStorageService.deleteObject}; the future ObjectCleanupJob removes the object
     * after {@code purge_after}. Idempotent: a repeat delete is a no-op.
     */
    @org.springframework.transaction.annotation.Transactional
    public void deleteDocument(UUID projectId, UUID documentId) {
        UUID userId = UserContextHolder.get().getUserId();
        if (!permissionClient.isProjectMember(projectId, userId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not a member of this project");
        }

        ProjectDocumentEntity doc = projectDocumentMapper.selectById(documentId);
        if (doc == null || Boolean.TRUE.equals(doc.getDeleted())) {
            return;
        }
        if (!projectId.equals(doc.getProjectId())) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Document does not belong to this project");
        }

        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();

        // Document + asset + binding share one lifecycle window, written in this one transaction.
        projectDocumentMapper.softDeleteById(documentId, userId, deletedAt, purgeAfter, updatedAt);
        if (doc.getFileAssetId() != null) {
            fileAssetMapper.softDeleteById(doc.getFileAssetId(), userId, deletedAt, purgeAfter, updatedAt);
            fileBindingMapper.softDeleteByFileId(doc.getFileAssetId(), userId, deletedAt, purgeAfter, updatedAt);
        }

        fileEventPublisher.publishRagDocumentDelete(
                new RagDocumentDeletePayload(documentId, doc.getWorkspaceId(), projectId, userId));
    }

    /**
     * Restores a soft-deleted project document within its 30-day window.
     *
     * <p>Checks the S3 object still exists (HeadObject) BEFORE reviving the metadata - refuses with
     * {@code STORAGE_OBJECT_MISSING} if it is gone, leaving the row soft-deleted. Restores the
     * document + asset + binding in one transaction and re-publishes {@code rag.document.index} so
     * ai-service re-indexes the document.
     */
    @org.springframework.transaction.annotation.Transactional
    public ProjectDocumentResponse restoreDocument(UUID projectId, UUID documentId) {
        UUID userId = UserContextHolder.get().getUserId();

        ProjectDocumentEntity doc = projectDocumentMapper.selectDeletedByIdForUpdate(documentId);
        if (doc == null) {
            throw new BizException(InfraErrorCode.FILE_NOT_FOUND, "Document not found in trash");
        }
        if (!projectId.equals(doc.getProjectId())) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Document does not belong to this project");
        }
        // Plan §2.6 (blocking review issue #4): a regular project member must NOT be able to restore
        // another member's document by UUID. Only the uploader (with the parent project still active,
        // so isProjectMember fail-closes on a deleted parent - "父级必须有效"), a PROJECT_ADMIN, or a
        // workspace OWNER/ADMIN may restore.
        requireDocumentManagePermission(doc, projectId, userId);

        if (!retentionClock.isRestorable(doc.getPurgeAfter())) {
            throw new BizException(InfraErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        // Object existence check (head/stat) on the document's object.
        if (!objectStorageService.objectExists(doc.getBucket(), doc.getObjectKey())) {
            throw new BizException(InfraErrorCode.STORAGE_OBJECT_MISSING,
                    "Object " + doc.getBucket() + "/" + doc.getObjectKey() + " is missing; cannot restore");
        }

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = projectDocumentMapper.restoreById(documentId, now, updatedAt);
        if (restored == 0) {
            throw new BizException(InfraErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        FileAssetEntity asset = null;
        if (doc.getFileAssetId() != null) {
            fileAssetMapper.restoreById(doc.getFileAssetId(), now, updatedAt);
            fileBindingMapper.restoreByFileId(doc.getFileAssetId(), now, updatedAt);
            asset = fileAssetMapper.selectById(doc.getFileAssetId());
        }

        // Re-publish rag.document.index so ai-service re-indexes the restored document.
        if (asset != null) {
            fileEventPublisher.publishRagDocumentIndex(new RagDocumentEventPayload(
                    documentId, asset.getId(), doc.getWorkspaceId(), projectId, doc.getTitle(),
                    doc.getBucket(), doc.getObjectKey(), asset.getContentType(),
                    asset.getSizeBytes() == null ? 0L : asset.getSizeBytes(), asset.getSha256(), userId));
        }

        return toResponse(doc, asset);
    }

    /**
     * Lists the soft-deleted project documents of one project (the trash list). Plan §2.6 (blocking
     * issue #5): the uploader OR a Project admin may view; a regular member sees only their OWN
     * uploads. The project must be active ({@code isProjectAdmin} / {@code isProjectMember}
     * fail-closed on a deleted parent). {@code restorable} is time-based here; the restore endpoint
     * re-checks object existence and parent validity.
     */
    /**
     * Document trash/restore authorization (plan §2.6, blocking review issue #4): the uploader (while
     * the parent project is still active - {@code isProjectMember} fail-closes on a deleted parent,
     * enforcing "父级必须有效"), OR a PROJECT_ADMIN, OR a workspace OWNER/ADMIN. A regular member
     * who is NOT the uploader must NOT restore another member's document.
     */
    private void requireDocumentManagePermission(ProjectDocumentEntity doc, UUID projectId, UUID userId) {
        if (userId.equals(doc.getCreatedBy()) && permissionClient.isProjectMember(projectId, userId)) {
            return;
        }
        if (permissionClient.isProjectAdmin(projectId, userId)) {
            return;
        }
        if (doc.getWorkspaceId() != null && permissionClient.isWorkspaceAdmin(doc.getWorkspaceId(), userId)) {
            return;
        }
        throw new BizException(InfraErrorCode.FORBIDDEN, "No permission to restore this document");
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public PageResult<TrashItemResponse> listDocumentTrash(UUID projectId, UUID workspaceId, int page, int size) {
        UUID userId = UserContextHolder.get().getUserId();
        boolean isProjectAdmin = permissionClient.isProjectAdmin(projectId, userId);
        boolean isMember = permissionClient.isProjectMember(projectId, userId);
        // Blocking issue #4: a Workspace OWNER/ADMIN who is NOT a project member may also view the
        // trash (plan §2.6). isWorkspaceAdmin fail-closes on a deleted parent.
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
        // An admin (project or workspace) sees every deleted document; a regular member sees only
        // the ones they uploaded.
        UUID uploaderFilter = (isProjectAdmin || isWorkspaceAdmin) ? null : userId;

        Page<ProjectDocumentEntity> pageParam = new Page<>(page, size);
        IPage<ProjectDocumentEntity> trashPage = projectDocumentMapper.selectTrashByProjectPage(pageParam, projectId, uploaderFilter);

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(d -> {
            long remainingSeconds = d.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, d.getPurgeAfter()).toSeconds());
            boolean restorable = d.getPurgeAfter() != null && retentionClock.isRestorable(d.getPurgeAfter());
            return new TrashItemResponse(
                    "DOCUMENT",
                    d.getId(),
                    d.getTitle(),
                    d.getWorkspaceId(),
                    d.getProjectId(),
                    d.getDeletedBy(),
                    d.getDeletedAt(),
                    d.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    private ProjectDocumentResponse toResponse(ProjectDocumentEntity doc, FileAssetEntity asset) {
        FileAssetResponse fileRes = null;
        if (asset != null) {
            fileRes = new FileAssetResponse(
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
        
        return new ProjectDocumentResponse(
                doc.getId(),
                doc.getProjectId(),
                doc.getTitle(),
                doc.getStatus(),
                fileRes,
                doc.getCreatedBy(),
                doc.getCreatedAt()
        );
    }
}
