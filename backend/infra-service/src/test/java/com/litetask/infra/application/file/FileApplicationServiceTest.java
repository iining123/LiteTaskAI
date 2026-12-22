package com.litetask.infra.application.file;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import com.litetask.common.security.CurrentUser;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FileApplicationServiceTest {

    @Mock private FileValidationService fileValidationService;
    @Mock private ObjectKeyFactory objectKeyFactory;
    @Mock private PersistFileAssetService persistFileAssetService;
    @Mock private ObjectStorageService objectStorageService;
    @Mock private StorageProperties storageProperties;
    @Mock private FileAssetMapper fileAssetMapper;
    @Mock private FileBindingMapper fileBindingMapper;
    @Mock private ProjectDocumentMapper projectDocumentMapper;
    @Mock private CorePermissionClient permissionClient;
    @Mock private FileAccessService fileAccessService;
    @Mock private FileEventPublisher fileEventPublisher;
    @Mock private RetentionClock retentionClock;

    @InjectMocks private FileApplicationService fileApplicationService;

    private final UUID userId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();

    private static final Instant NOW = Instant.parse("2026-02-20T10:00:00Z");
    private static final Instant PURGE_AFTER = NOW.plus(Duration.ofDays(30));
    private static final LocalDateTime UPDATED_AT = LocalDateTime.parse("2026-02-20T10:00:00");

    @BeforeEach
    void setUp() {
        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Test User"));
        lenient().when(retentionClock.now()).thenReturn(NOW);
        lenient().when(retentionClock.purgeAfter(NOW)).thenReturn(PURGE_AFTER);
        lenient().when(retentionClock.nowLocal()).thenReturn(UPDATED_AT);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void upload_Success() {
        MockMultipartFile file = new MockMultipartFile("file", "test.txt", "text/plain", "content".getBytes());
        FileCategory category = FileCategory.TEMP;

        ValidatedFile vf = new ValidatedFile("test.txt", "text/plain", 7, "sha256", "content".getBytes());
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(fileValidationService.validate(file, category)).thenReturn(vf);
        when(storageProperties.resolveBucket(anyString())).thenReturn("litetask-temp");
        when(objectKeyFactory.key(eq(category), any(UUID.class), eq("test.txt"))).thenReturn("temp/test.txt");

        FileAssetEntity assetEntity = new FileAssetEntity();
        assetEntity.setId(UUID.randomUUID());
        assetEntity.setOriginalFilename("test.txt");
        assetEntity.setContentType("text/plain");
        assetEntity.setSizeBytes(7L);
        assetEntity.setSha256("sha256");
        assetEntity.setCategory(category.name());
        assetEntity.setUploadedBy(userId);
        assetEntity.setCreatedAt(LocalDateTime.now());

        PersistedUpload persisted = new PersistedUpload(assetEntity, null, null);
        when(persistFileAssetService.persistStandaloneAsset(eq(workspaceId), eq(projectId), eq(userId), eq("litetask-temp"), eq("temp/test.txt"), eq(vf), eq(category)))
                .thenReturn(persisted);

        FileAssetResponse response = fileApplicationService.upload(file, workspaceId, projectId, category);

        assertNotNull(response);
        assertEquals("test.txt", response.filename());
        verify(objectStorageService).putObject(eq("litetask-temp"), eq("temp/test.txt"), any(), eq(7L), eq("text/plain"));
    }

    @Test
    void upload_NoPermission() {
        MockMultipartFile file = new MockMultipartFile("file", "test.txt", "text/plain", "content".getBytes());
        FileCategory category = FileCategory.TEMP;

        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);

        assertThrows(BizException.class, () -> fileApplicationService.upload(file, workspaceId, projectId, category));
        verifyNoInteractions(objectStorageService);
    }

    // --- delete: soft-deletes metadata, KEEPS the S3 object (requirement #2 / #8) ---

    @Test
    void deleteFile_softDeletesMetadataAndKeepsObject() {
        UUID fileId = UUID.randomUUID();
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(fileId);
        asset.setBucket("bucket");
        asset.setObjectKey("key");
        asset.setUploadedBy(userId); // uploader may trash their own file
        asset.setDeleted(false);

        when(fileAssetMapper.selectById(fileId)).thenReturn(asset);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of()); // no ISSUE_ATTACHMENT binding

        fileApplicationService.deleteFile(fileId);

        verify(fileAssetMapper).softDeleteById(eq(fileId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(fileBindingMapper).softDeleteByFileId(eq(fileId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(fileAssetMapper, never()).updateById(any(FileAssetEntity.class));
        verify(fileAssetMapper, never()).deleteById(any(java.io.Serializable.class));
        // The delete path must NOT remove the S3 object (it is retained for the 30-day window).
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
        verifyNoInteractions(fileEventPublisher);
    }

    @Test
    void deleteFile_issueAttachment_publishesDeletedEventAndKeepsObject() {
        UUID fileId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(fileId);
        asset.setBucket("bucket");
        asset.setObjectKey("key");
        asset.setUploadedBy(userId); // uploader may trash their own file
        asset.setDeleted(false);

        FileBindingEntity binding = new FileBindingEntity();
        binding.setId(UUID.randomUUID());
        binding.setFileId(fileId);
        binding.setTargetType(FileBindingType.ISSUE_ATTACHMENT.name());
        binding.setTargetId(issueId);
        binding.setDeleted(false);

        when(fileAssetMapper.selectById(fileId)).thenReturn(asset);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding));

        fileApplicationService.deleteFile(fileId);

        ArgumentCaptor<IssueAttachmentEventPayload> captor = ArgumentCaptor.forClass(IssueAttachmentEventPayload.class);
        verify(fileEventPublisher).publishIssueAttachmentDeleted(captor.capture());
        IssueAttachmentEventPayload payload = captor.getValue();
        assertEquals(issueId, payload.issueId());
        assertEquals(fileId, payload.fileId());
        assertEquals(userId, payload.actorId());
        verify(fileAssetMapper).softDeleteById(eq(fileId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(fileBindingMapper).softDeleteByFileId(eq(fileId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
    }

    @Test
    void deleteFile_projectDocument_softDeletesDocumentAndPublishesRagDelete() {
        // The generic File API must recognize a PROJECT_DOCUMENT binding: deleting the file_asset also
        // soft-deletes the project_documents row (no dangling active document) and drops the RAG
        // vectors (plan §9.1, blocking issue #2).
        UUID fileId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(fileId);
        asset.setBucket("bucket");
        asset.setObjectKey("key");
        asset.setUploadedBy(userId);
        asset.setDeleted(false);

        ProjectDocumentEntity document = new ProjectDocumentEntity();
        document.setId(documentId);
        document.setFileAssetId(fileId);
        document.setWorkspaceId(workspaceId);
        document.setProjectId(projectId);
        document.setDeleted(false);

        when(fileAssetMapper.selectById(fileId)).thenReturn(asset);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of()); // no ISSUE_ATTACHMENT binding
        when(projectDocumentMapper.selectByFileAssetId(fileId)).thenReturn(document);

        fileApplicationService.deleteFile(fileId);

        verify(fileAssetMapper).softDeleteById(eq(fileId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(fileBindingMapper).softDeleteByFileId(eq(fileId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(projectDocumentMapper).softDeleteById(eq(documentId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        ArgumentCaptor<RagDocumentDeletePayload> captor = ArgumentCaptor.forClass(RagDocumentDeletePayload.class);
        verify(fileEventPublisher).publishRagDocumentDelete(captor.capture());
        assertEquals(documentId, captor.getValue().documentId());
        assertEquals(projectId, captor.getValue().projectId());
        assertEquals(userId, captor.getValue().actorId());
        verify(fileEventPublisher, never()).publishIssueAttachmentDeleted(any());
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
    }

    @Test
    void deleteFile_alreadyDeleted_isIdempotent() {
        UUID fileId = UUID.randomUUID();
        // selectById (TableLogic) returns null for an already-soft-deleted asset.
        when(fileAssetMapper.selectById(fileId)).thenReturn(null);

        fileApplicationService.deleteFile(fileId);

        verify(fileAssetMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verify(fileBindingMapper, never()).softDeleteByFileId(any(), any(), any(), any(), any());
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
        verifyNoInteractions(fileEventPublisher);
    }

    @Test
    void deleteFile_NoPermission() {
        UUID fileId = UUID.randomUUID();
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(fileId);
        asset.setUploadedBy(UUID.randomUUID()); // someone else's file
        asset.setProjectId(projectId);
        asset.setWorkspaceId(workspaceId);
        asset.setDeleted(false);

        when(fileAssetMapper.selectById(fileId)).thenReturn(asset);
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(false);

        assertThrows(BizException.class, () -> fileApplicationService.deleteFile(fileId));

        verify(fileAssetMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
    }

    // --- restore: object existence gate, expiry, attachment created event ---

    @Test
    void restoreFile_success_restoresAndPublishesAttachmentCreated() {
        UUID fileId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        FileAssetEntity asset = deletedAsset(fileId, userId);

        FileBindingEntity binding = new FileBindingEntity();
        binding.setFileId(fileId);
        binding.setTargetType(FileBindingType.ISSUE_ATTACHMENT.name());
        binding.setTargetId(issueId);

        when(fileAssetMapper.selectDeletedByIdForUpdate(fileId)).thenReturn(asset);
        when(retentionClock.isRestorable(PURGE_AFTER)).thenReturn(true);
        when(objectStorageService.objectExists("bucket", "key")).thenReturn(true);
        when(fileAssetMapper.restoreById(eq(fileId), eq(NOW), eq(UPDATED_AT))).thenReturn(1);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding));

        FileAssetResponse response = fileApplicationService.restoreFile(fileId);

        assertNotNull(response);
        verify(objectStorageService).objectExists("bucket", "key");
        verify(fileAssetMapper).restoreById(eq(fileId), eq(NOW), eq(UPDATED_AT));
        verify(fileBindingMapper).restoreByFileId(eq(fileId), eq(NOW), eq(UPDATED_AT));
        verify(fileEventPublisher).publishIssueAttachmentCreated(any(IssueAttachmentEventPayload.class));
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
    }

    @Test
    void restoreFile_projectDocument_restoresDocumentAndPublishesRagIndex() {
        // Symmetric to deleteFile: restoring a PROJECT_DOCUMENT-bound file also revives the
        // project_documents row and re-publishes rag.document.index so ai-service re-indexes it.
        UUID fileId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        FileAssetEntity asset = deletedAsset(fileId, userId);
        asset.setContentType("text/plain");
        asset.setSizeBytes(7L);
        asset.setSha256("sha256");

        ProjectDocumentEntity document = new ProjectDocumentEntity();
        document.setId(documentId);
        document.setFileAssetId(fileId);
        document.setWorkspaceId(workspaceId);
        document.setProjectId(projectId);
        document.setTitle("spec.txt");
        document.setBucket("bucket");
        document.setObjectKey("key");
        document.setDeleted(true);

        when(fileAssetMapper.selectDeletedByIdForUpdate(fileId)).thenReturn(asset);
        when(retentionClock.isRestorable(PURGE_AFTER)).thenReturn(true);
        when(objectStorageService.objectExists("bucket", "key")).thenReturn(true);
        when(fileAssetMapper.restoreById(eq(fileId), eq(NOW), eq(UPDATED_AT))).thenReturn(1);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of()); // no ISSUE_ATTACHMENT binding
        when(projectDocumentMapper.selectByFileAssetId(fileId)).thenReturn(document);

        fileApplicationService.restoreFile(fileId);

        verify(projectDocumentMapper).restoreById(eq(documentId), eq(NOW), eq(UPDATED_AT));
        ArgumentCaptor<RagDocumentEventPayload> captor = ArgumentCaptor.forClass(RagDocumentEventPayload.class);
        verify(fileEventPublisher).publishRagDocumentIndex(captor.capture());
        assertEquals(documentId, captor.getValue().documentId());
        assertEquals(fileId, captor.getValue().fileAssetId());
        assertEquals(projectId, captor.getValue().projectId());
        assertEquals(userId, captor.getValue().actorId());
        verify(fileEventPublisher, never()).publishIssueAttachmentCreated(any());
    }

    @Test
    void restoreFile_objectMissing_throwsAndDoesNotRestore() {
        UUID fileId = UUID.randomUUID();
        FileAssetEntity asset = deletedAsset(fileId, userId);

        when(fileAssetMapper.selectDeletedByIdForUpdate(fileId)).thenReturn(asset);
        when(retentionClock.isRestorable(PURGE_AFTER)).thenReturn(true);
        when(objectStorageService.objectExists("bucket", "key")).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> fileApplicationService.restoreFile(fileId));
        assertEquals(InfraErrorCode.STORAGE_OBJECT_MISSING, ex.getErrorCode());
        verify(fileAssetMapper, never()).restoreById(any(), any(), any());
        verify(fileBindingMapper, never()).restoreByFileId(any(), any(), any());
        verify(fileEventPublisher, never()).publishIssueAttachmentCreated(any());
    }

    @Test
    void restoreFile_expired_throwsRestoreExpired() {
        UUID fileId = UUID.randomUUID();
        FileAssetEntity asset = deletedAsset(fileId, userId);

        when(fileAssetMapper.selectDeletedByIdForUpdate(fileId)).thenReturn(asset);
        when(retentionClock.isRestorable(PURGE_AFTER)).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> fileApplicationService.restoreFile(fileId));
        assertEquals(InfraErrorCode.RESOURCE_RESTORE_EXPIRED, ex.getErrorCode());
        // Expiry is checked before the object existence gate.
        verify(objectStorageService, never()).objectExists(anyString(), anyString());
        verify(fileAssetMapper, never()).restoreById(any(), any(), any());
    }

    @Test
    void restoreFile_notInTrash_throwsNotFound() {
        UUID fileId = UUID.randomUUID();
        when(fileAssetMapper.selectDeletedByIdForUpdate(fileId)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> fileApplicationService.restoreFile(fileId));
        assertEquals(InfraErrorCode.FILE_NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void restoreFile_notUploaderNotAdmin_forbidden() {
        UUID fileId = UUID.randomUUID();
        FileAssetEntity asset = deletedAsset(fileId, UUID.randomUUID()); // someone else's file
        asset.setProjectId(projectId);
        asset.setWorkspaceId(workspaceId);

        when(fileAssetMapper.selectDeletedByIdForUpdate(fileId)).thenReturn(asset);
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> fileApplicationService.restoreFile(fileId));
        assertEquals(InfraErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(objectStorageService, never()).objectExists(anyString(), anyString());
    }

    @Test
    void restoreFile_workspaceIconUploaderNotWorkspaceAdmin_forbidden() {
        // Blocking issue #4: a workspace-scoped file (projectId == null, e.g. an icon) uploader must
        // NOT bypass parent-validity - the old form short-circuited on projectId == null and let the
        // uploader through even after the workspace was soft-deleted. Now the uploader path for a
        // workspace-scoped file requires isWorkspaceAdmin (which fail-closes on a deleted workspace).
        UUID fileId = UUID.randomUUID();
        FileAssetEntity asset = deletedAsset(fileId, userId); // uploader = current user
        asset.setProjectId(null);
        asset.setWorkspaceId(workspaceId);
        when(fileAssetMapper.selectDeletedByIdForUpdate(fileId)).thenReturn(asset);
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> fileApplicationService.restoreFile(fileId));
        assertEquals(InfraErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(objectStorageService, never()).objectExists(anyString(), anyString());
    }

    @Test
    void listFileTrash_returnsPaginatedTrash() {
        FileAssetEntity asset = deletedAsset(UUID.randomUUID(), userId);
        asset.setProjectId(projectId);

        Page<FileAssetEntity> page = new Page<>();
        page.setRecords(List.of(asset));
        page.setTotal(1L);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(fileAssetMapper.selectTrashByProjectPage(any(IPage.class), eq(projectId), any())).thenReturn(page);

        PageResult<TrashItemResponse> result = fileApplicationService.listFileTrash(projectId, null, 1, 20);

        assertEquals(1, result.getItems().size());
        assertEquals("FILE", result.getItems().get(0).resourceType());
        assertEquals(asset.getId(), result.getItems().get(0).resourceId());
    }

    @Test
    void listFileTrash_workspaceAdminNotMemberSeesAll() {
        // Blocking issue #4: a Workspace OWNER/ADMIN who is NOT a project member may view the trash
        // (plan §2.6); uploaderFilter is null (sees all, like a project admin). The project must
        // actually belong to the supplied workspace (cross-workspace leak fix).
        FileAssetEntity asset = deletedAsset(UUID.randomUUID(), UUID.randomUUID()); // someone else's
        asset.setProjectId(projectId);
        asset.setWorkspaceId(workspaceId);
        Page<FileAssetEntity> page = new Page<>();
        page.setRecords(List.of(asset));
        page.setTotal(1L);
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);
        when(permissionClient.getProjectWorkspaceId(projectId, userId)).thenReturn(workspaceId);
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(true);
        org.mockito.ArgumentCaptor<UUID> captor = org.mockito.ArgumentCaptor.forClass(UUID.class);
        when(fileAssetMapper.selectTrashByProjectPage(any(IPage.class), eq(projectId), captor.capture())).thenReturn(page);

        PageResult<TrashItemResponse> result = fileApplicationService.listFileTrash(projectId, workspaceId, 1, 20);

        assertEquals(1, result.getItems().size());
        // uploaderFilter is null (workspace admin sees all), not the user's own id.
        assertNull(captor.getValue());
    }

    @Test
    void listFileTrash_workspaceIdNotMatchingProject_forbidden() {
        // Cross-workspace leak fix: a Workspace A admin passes workspaceId=A but projectId=Workspace
        // B's project. getProjectWorkspaceId returns B's workspace, which != A -> FORBIDDEN, and the
        // trash query never runs.
        UUID otherWorkspace = UUID.randomUUID();
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);
        when(permissionClient.getProjectWorkspaceId(projectId, userId)).thenReturn(otherWorkspace);

        BizException ex = assertThrows(BizException.class,
                () -> fileApplicationService.listFileTrash(projectId, workspaceId, 1, 20));
        assertEquals(InfraErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(permissionClient, never()).isWorkspaceAdmin(any(), any());
        verify(fileAssetMapper, never()).selectTrashByProjectPage(any(IPage.class), any(), any());
    }

    @Test
    void listFileTrash_nonMemberNonWorkspaceAdmin_forbidden() {
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);
        when(permissionClient.getProjectWorkspaceId(projectId, userId)).thenReturn(workspaceId);
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(false);

        BizException ex = assertThrows(BizException.class,
                () -> fileApplicationService.listFileTrash(projectId, workspaceId, 1, 20));
        assertEquals(InfraErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(fileAssetMapper, never()).selectTrashByProjectPage(any(IPage.class), any(), any());
    }

    private FileAssetEntity deletedAsset(UUID fileId, UUID uploaderId) {
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(fileId);
        asset.setBucket("bucket");
        asset.setObjectKey("key");
        asset.setOriginalFilename("test.txt");
        asset.setContentType("text/plain");
        asset.setSizeBytes(7L);
        asset.setUploadedBy(uploaderId);
        asset.setDeleted(true);
        asset.setDeletedAt(NOW);
        asset.setPurgeAfter(PURGE_AFTER);
        asset.setLifecycleVersion(1L);
        return asset;
    }
}
