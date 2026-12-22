package com.litetask.infra.application.file;

import com.litetask.infra.application.file.FileValidationService.ValidatedFile;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.domain.file.FileBindingEntity;
import com.litetask.infra.domain.file.FileBindingType;
import com.litetask.infra.domain.file.FileCategory;
import com.litetask.infra.domain.file.ProjectDocumentEntity;
import com.litetask.infra.domain.file.ProjectDocumentStatus;
import com.litetask.infra.dto.event.IssueAttachmentEventPayload;
import com.litetask.infra.dto.event.RagDocumentEventPayload;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Transactional persistence of file metadata. Each public method runs in its own transaction so the
 * file_assets / file_bindings / project_documents rows for one upload commit atomically. The
 * orchestrator ({@link FileApplicationService}) calls these after the S3 object is written and
 * catches failures to delete the now-orphaned object.
 */
@Service
@RequiredArgsConstructor
public class PersistFileAssetService {

    private final FileAssetMapper fileAssetMapper;
    private final FileBindingMapper fileBindingMapper;
    private final ProjectDocumentMapper projectDocumentMapper;
    private final FileEventPublisher fileEventPublisher;

    /** Result of a persist call; only the relevant fields are non-null. */
    public record PersistedUpload(
            /** The inserted file asset. */
            FileAssetEntity asset,
            /** The inserted binding, or {@code null} when the flow returns none. */
            FileBindingEntity binding,
            /** The inserted project document, or {@code null} for non-document flows. */
            ProjectDocumentEntity document
    ) {}

    /** Generic upload — only the file_assets row, no binding. */
    @Transactional
    public PersistedUpload persistStandaloneAsset(UUID workspaceId, UUID projectId, UUID uploaderId,
                                                  String bucket, String objectKey, ValidatedFile vf, FileCategory category) {
        FileAssetEntity asset = insertAsset(workspaceId, projectId, uploaderId, bucket, objectKey, vf, category);
        return new PersistedUpload(asset, null, null);
    }

    /** Issue attachment — file_assets + file_bindings (ISSUE_ATTACHMENT → issueId). */
    @Transactional
    public PersistedUpload persistIssueAttachment(UUID workspaceId, UUID projectId, UUID issueId, UUID uploaderId,
                                                   String bucket, String objectKey, ValidatedFile vf) {
        FileAssetEntity asset = insertAsset(workspaceId, projectId, uploaderId, bucket, objectKey, vf, FileCategory.ATTACHMENT);
        FileBindingEntity binding = insertBinding(asset, FileBindingType.ISSUE_ATTACHMENT, issueId, uploaderId);
        // Publish the counter-sync event in-transaction so an MQ failure rolls back the asset/binding
        // rows (and, via FileApplicationService, the S3 upload) — same strict-reliability contract as
        // the RAG document events.
        fileEventPublisher.publishIssueAttachmentCreated(
                new IssueAttachmentEventPayload(issueId, asset.getId(), uploaderId));
        return new PersistedUpload(asset, binding, null);
    }

    /** Avatar upload — file_assets + file_bindings (AVATAR → userId). */
    @Transactional
    public PersistedUpload persistAvatar(UUID userId, String bucket, String objectKey, ValidatedFile vf) {
        FileAssetEntity asset = insertAsset(null, null, userId, bucket, objectKey, vf, FileCategory.AVATAR);
        FileBindingEntity binding = insertBinding(asset, FileBindingType.AVATAR, userId, userId);
        return new PersistedUpload(asset, binding, null);
    }

    /** Icon upload — file_assets + file_bindings (ICON → target workspace/project id). */
    @Transactional
    public PersistedUpload persistIcon(UUID targetId, UUID uploaderId, String bucket, String objectKey, ValidatedFile vf) {
        FileAssetEntity asset = insertAsset(null, null, uploaderId, bucket, objectKey, vf, FileCategory.ICON);
        FileBindingEntity binding = insertBinding(asset, FileBindingType.ICON, targetId, uploaderId);
        return new PersistedUpload(asset, binding, null);
    }

    /** Project document — file_assets + file_bindings (PROJECT_DOCUMENT → projectId) + project_documents + rag event. */
    @Transactional
    public PersistedUpload persistProjectDocument(UUID documentId, UUID workspaceId, UUID projectId, UUID uploaderId,
                                                   String bucket, String objectKey, String title, ValidatedFile vf) {
        FileAssetEntity asset = insertAsset(workspaceId, projectId, uploaderId, bucket, objectKey, vf, FileCategory.PROJECT_DOCUMENT);
        ProjectDocumentEntity doc = new ProjectDocumentEntity();
        doc.setId(documentId);
        doc.setProjectId(projectId);
        doc.setWorkspaceId(workspaceId);
        doc.setFileAssetId(asset.getId());
        doc.setTitle(title);
        doc.setBucket(bucket);
        doc.setObjectKey(objectKey);
        doc.setStatus(ProjectDocumentStatus.PENDING.name());
        doc.setCreatedBy(uploaderId);
        doc.setDeleted(false);
        projectDocumentMapper.insert(doc);

        insertBinding(asset, FileBindingType.PROJECT_DOCUMENT, projectId, uploaderId);

        // Publish rag.document.index within this transaction; delivered AFTER_COMMIT by FileEventPublisher.
        fileEventPublisher.publishRagDocumentIndex(new RagDocumentEventPayload(
                documentId, asset.getId(), workspaceId, projectId, title,
                bucket, objectKey, vf.contentType(), vf.size(), vf.sha256(), uploaderId));

        return new PersistedUpload(asset, null, doc);
    }

    private FileAssetEntity insertAsset(UUID workspaceId, UUID projectId, UUID uploaderId,
                                        String bucket, String objectKey, ValidatedFile vf, FileCategory category) {
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(UUID.randomUUID());
        asset.setWorkspaceId(workspaceId);
        asset.setProjectId(projectId);
        asset.setBucket(bucket);
        asset.setObjectKey(objectKey);
        asset.setOriginalFilename(vf.filename());
        asset.setContentType(vf.contentType());
        asset.setSizeBytes(vf.size());
        asset.setSha256(vf.sha256());
        asset.setUploadedBy(uploaderId);
        asset.setCategory(category.name());
        asset.setDeleted(false);
        fileAssetMapper.insert(asset);
        return asset;
    }

    private FileBindingEntity insertBinding(FileAssetEntity asset, FileBindingType type, UUID targetId, UUID createdBy) {
        FileBindingEntity binding = new FileBindingEntity();
        binding.setId(UUID.randomUUID());
        binding.setFileId(asset.getId());
        binding.setTargetType(type.name());
        binding.setTargetId(targetId);
        binding.setWorkspaceId(asset.getWorkspaceId());
        binding.setProjectId(asset.getProjectId());
        binding.setCreatedBy(createdBy);
        binding.setDeleted(false);
        fileBindingMapper.insert(binding);
        return binding;
    }
}
