package com.litetask.infra.application.document;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.file.FileEventPublisher;
import com.litetask.infra.application.file.FileValidationService;
import com.litetask.infra.application.file.FileValidationService.ValidatedFile;
import com.litetask.infra.application.file.ObjectKeyFactory;
import com.litetask.infra.application.file.PersistFileAssetService;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.domain.file.FileCategory;
import com.litetask.infra.domain.file.ProjectDocumentEntity;
import com.litetask.infra.domain.permission.CorePermissionClient;
import com.litetask.infra.dto.event.RagDocumentDeletePayload;
import com.litetask.infra.dto.event.RagDocumentEventPayload;
import com.litetask.infra.dto.response.ProjectDocumentResponse;
import com.litetask.infra.dto.response.TrashItemResponse;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProjectDocumentApplicationServiceTest {

    @Mock FileValidationService fileValidationService;
    @Mock ObjectKeyFactory objectKeyFactory;
    @Mock PersistFileAssetService persistFileAssetService;
    @Mock ObjectStorageService objectStorageService;
    @Mock StorageProperties storageProperties;
    @Mock CorePermissionClient permissionClient;
    @Mock ProjectDocumentMapper projectDocumentMapper;
    @Mock FileAssetMapper fileAssetMapper;
    @Mock FileBindingMapper fileBindingMapper;
    @Mock FileEventPublisher fileEventPublisher;
    @Mock RetentionClock retentionClock;

    @InjectMocks ProjectDocumentApplicationService projectDocumentApplicationService;

    UUID userId = UUID.randomUUID();
    UUID workspaceId = UUID.randomUUID();
    UUID projectId = UUID.randomUUID();

    private static final Instant NOW = Instant.parse("2026-02-20T10:00:00Z");
    private static final Instant PURGE_AFTER = NOW.plus(Duration.ofDays(30));
    private static final LocalDateTime UPDATED_AT = LocalDateTime.parse("2026-02-20T10:00:00");

    @BeforeEach
    void setUp() {
        UserContextHolder.set(new CurrentUser(userId, "testuser", null));
        lenient().when(retentionClock.now()).thenReturn(NOW);
        lenient().when(retentionClock.purgeAfter(NOW)).thenReturn(PURGE_AFTER);
        lenient().when(retentionClock.nowLocal()).thenReturn(UPDATED_AT);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void uploadDocument_success() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "test.pdf", "application/pdf", "dummy".getBytes());
        String title = "Test Doc";
        ValidatedFile vf = new ValidatedFile("test.pdf", "application/pdf", 5L, "hash", "dummy".getBytes());

        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(fileValidationService.validate(any(), eq(FileCategory.PROJECT_DOCUMENT))).thenReturn(vf);
        when(storageProperties.resolveBucket(anyString())).thenReturn("test-bucket");

        String mockKey = "rag-documents/" + workspaceId + "/" + projectId + "/docId/test.pdf";
        when(objectKeyFactory.projectDocumentKey(eq(workspaceId), eq(projectId), any(UUID.class), eq("test.pdf")))
                .thenReturn(mockKey);

        ProjectDocumentEntity mockDoc = new ProjectDocumentEntity();
        mockDoc.setId(UUID.randomUUID());
        FileAssetEntity mockAsset = new FileAssetEntity();
        mockAsset.setSizeBytes(5L);
        PersistFileAssetService.PersistedUpload persisted = new PersistFileAssetService.PersistedUpload(mockAsset, null, mockDoc);

        when(persistFileAssetService.persistProjectDocument(
                any(), any(), any(), any(),
                anyString(), anyString(), anyString(), any()
        )).thenReturn(persisted);

        ProjectDocumentResponse response = projectDocumentApplicationService.uploadDocument(file, workspaceId, projectId, title);

        assertThat(response).isNotNull();
        verify(objectStorageService).putObject(eq("test-bucket"), eq(mockKey), any(), eq(5L), eq("application/pdf"));
        verify(persistFileAssetService).persistProjectDocument(any(UUID.class), eq(workspaceId), eq(projectId), eq(userId), eq("test-bucket"), eq(mockKey), eq(title), eq(vf));
    }

    @Test
    void uploadDocument_noPermission() {
        MockMultipartFile file = new MockMultipartFile("file", "test.pdf", "application/pdf", "dummy".getBytes());
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);

        assertThatThrownBy(() -> projectDocumentApplicationService.uploadDocument(file, workspaceId, projectId, "Title"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("Not a member");

        verifyNoInteractions(objectStorageService);
        verifyNoInteractions(persistFileAssetService);
    }

    // --- delete: soft-deletes doc + asset + binding, KEEPS the object (requirement #2 / #8) ---

    @Test
    void deleteDocument_softDeletesAndPublishesRagDeleteAndKeepsObject() {
        UUID documentId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        ProjectDocumentEntity doc = new ProjectDocumentEntity();
        doc.setId(documentId);
        doc.setProjectId(projectId);
        doc.setWorkspaceId(workspaceId);
        doc.setBucket("rag-bucket");
        doc.setObjectKey("rag-documents/x/y/test.pdf");
        doc.setFileAssetId(assetId);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(projectDocumentMapper.selectById(documentId)).thenReturn(doc);

        projectDocumentApplicationService.deleteDocument(projectId, documentId);

        // Document + asset + binding share one lifecycle window, written in this one transaction.
        verify(projectDocumentMapper).softDeleteById(eq(documentId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(fileAssetMapper).softDeleteById(eq(assetId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(fileBindingMapper).softDeleteByFileId(eq(assetId), eq(userId), eq(NOW), eq(PURGE_AFTER), eq(UPDATED_AT));
        verify(fileEventPublisher).publishRagDocumentDelete(any(RagDocumentDeletePayload.class));
        verify(projectDocumentMapper, never()).deleteById(any(java.io.Serializable.class));
        // The delete path must NOT remove the S3 object (retained for the 30-day window).
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
    }

    @Test
    void deleteDocument_noPermissionThrows() {
        UUID documentId = UUID.randomUUID();
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);

        assertThatThrownBy(() -> projectDocumentApplicationService.deleteDocument(projectId, documentId))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("Not a member");

        verify(fileEventPublisher, never()).publishRagDocumentDelete(any());
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
    }

    // --- restore: object existence gate, expiry, rag.document.index ---

    @Test
    void restoreDocument_success_restoresAndPublishesRagIndex() {
        UUID documentId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        ProjectDocumentEntity doc = deletedDoc(documentId, assetId);
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(assetId);
        asset.setContentType("application/pdf");
        asset.setSizeBytes(5L);
        asset.setSha256("hash");

        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(projectDocumentMapper.selectDeletedByIdForUpdate(documentId)).thenReturn(doc);
        when(retentionClock.isRestorable(PURGE_AFTER)).thenReturn(true);
        when(objectStorageService.objectExists("rag-bucket", "rag-documents/x/y/test.pdf")).thenReturn(true);
        when(projectDocumentMapper.restoreById(eq(documentId), eq(NOW), eq(UPDATED_AT))).thenReturn(1);
        when(fileAssetMapper.selectById(assetId)).thenReturn(asset);

        ProjectDocumentResponse response = projectDocumentApplicationService.restoreDocument(projectId, documentId);

        assertThat(response).isNotNull();
        verify(objectStorageService).objectExists("rag-bucket", "rag-documents/x/y/test.pdf");
        verify(projectDocumentMapper).restoreById(eq(documentId), eq(NOW), eq(UPDATED_AT));
        verify(fileAssetMapper).restoreById(eq(assetId), eq(NOW), eq(UPDATED_AT));
        verify(fileBindingMapper).restoreByFileId(eq(assetId), eq(NOW), eq(UPDATED_AT));
        verify(fileEventPublisher).publishRagDocumentIndex(any(RagDocumentEventPayload.class));
        verify(objectStorageService, never()).deleteObject(anyString(), anyString());
    }

    @Test
    void restoreDocument_objectMissing_throwsAndDoesNotRestore() {
        UUID documentId = UUID.randomUUID();
        ProjectDocumentEntity doc = deletedDoc(documentId, UUID.randomUUID());

        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(projectDocumentMapper.selectDeletedByIdForUpdate(documentId)).thenReturn(doc);
        when(retentionClock.isRestorable(PURGE_AFTER)).thenReturn(true);
        when(objectStorageService.objectExists("rag-bucket", "rag-documents/x/y/test.pdf")).thenReturn(false);

        assertThatThrownBy(() -> projectDocumentApplicationService.restoreDocument(projectId, documentId))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("missing");

        verify(projectDocumentMapper, never()).restoreById(any(), any(), any());
        verify(fileAssetMapper, never()).restoreById(any(), any(), any());
        verify(fileEventPublisher, never()).publishRagDocumentIndex(any());
    }

    @Test
    void restoreDocument_expired_throwsRestoreExpired() {
        UUID documentId = UUID.randomUUID();
        ProjectDocumentEntity doc = deletedDoc(documentId, UUID.randomUUID());

        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(projectDocumentMapper.selectDeletedByIdForUpdate(documentId)).thenReturn(doc);
        when(retentionClock.isRestorable(PURGE_AFTER)).thenReturn(false);

        assertThatThrownBy(() -> projectDocumentApplicationService.restoreDocument(projectId, documentId))
                .isInstanceOf(BizException.class);
        verify(objectStorageService, never()).objectExists(anyString(), anyString());
        verify(projectDocumentMapper, never()).restoreById(any(), any(), any());
    }

    @Test
    void restoreDocument_notInTrash_throwsNotFound() {
        UUID documentId = UUID.randomUUID();
        when(projectDocumentMapper.selectDeletedByIdForUpdate(documentId)).thenReturn(null);

        assertThatThrownBy(() -> projectDocumentApplicationService.restoreDocument(projectId, documentId))
                .isInstanceOf(BizException.class);
    }

    @Test
    void restoreDocument_regularMemberCannotRestoreOthersDocument() {
        // Blocking review issue #4: a regular project member (not the uploader, not an admin) must
        // NOT restore another member's document by UUID.
        UUID documentId = UUID.randomUUID();
        ProjectDocumentEntity doc = deletedDoc(documentId, UUID.randomUUID());
        doc.setCreatedBy(UUID.randomUUID()); // uploaded by someone else
        when(projectDocumentMapper.selectDeletedByIdForUpdate(documentId)).thenReturn(doc);
        // Not the uploader -> the uploader branch short-circuits before isProjectMember; not an admin.
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(false);

        assertThatThrownBy(() -> projectDocumentApplicationService.restoreDocument(projectId, documentId))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("No permission to restore this document");

        verify(projectDocumentMapper, never()).restoreById(any(), any(), any());
        verify(fileEventPublisher, never()).publishRagDocumentIndex(any());
    }

    @Test
    void listDocumentTrash_returnsPaginatedTrash() {
        ProjectDocumentEntity doc = deletedDoc(UUID.randomUUID(), UUID.randomUUID());

        Page<ProjectDocumentEntity> page = new Page<>();
        page.setRecords(java.util.List.of(doc));
        page.setTotal(1L);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(projectDocumentMapper.selectTrashByProjectPage(any(IPage.class), eq(projectId), any())).thenReturn(page);

        PageResult<TrashItemResponse> result = projectDocumentApplicationService.listDocumentTrash(projectId, null, 1, 20);

        assertThat(result.getItems()).hasSize(1);
        assertThat(result.getItems().get(0).resourceType()).isEqualTo("DOCUMENT");
    }

    @Test
    void listDocumentTrash_workspaceAdminNotMemberSeesAll() {
        // Blocking issue #4: a Workspace OWNER/ADMIN who is NOT a project member may view the trash
        // (plan §2.6); uploaderFilter is null (sees all, like a project admin). The project must
        // actually belong to the supplied workspace (cross-workspace leak fix).
        ProjectDocumentEntity doc = deletedDoc(UUID.randomUUID(), UUID.randomUUID());
        Page<ProjectDocumentEntity> page = new Page<>();
        page.setRecords(java.util.List.of(doc));
        page.setTotal(1L);
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);
        when(permissionClient.getProjectWorkspaceId(projectId, userId)).thenReturn(workspaceId);
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(true);
        org.mockito.ArgumentCaptor<UUID> captor = org.mockito.ArgumentCaptor.forClass(UUID.class);
        when(projectDocumentMapper.selectTrashByProjectPage(any(IPage.class), eq(projectId), captor.capture())).thenReturn(page);

        PageResult<TrashItemResponse> result =
                projectDocumentApplicationService.listDocumentTrash(projectId, workspaceId, 1, 20);

        assertThat(result.getItems()).hasSize(1);
        assertThat(captor.getValue()).isNull();
    }

    @Test
    void listDocumentTrash_workspaceIdNotMatchingProject_forbidden() {
        // Cross-workspace leak fix: Workspace A admin passes workspaceId=A but projectId=Workspace
        // B's project -> getProjectWorkspaceId returns B's workspace != A -> FORBIDDEN.
        UUID otherWorkspace = UUID.randomUUID();
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(false);
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);
        when(permissionClient.getProjectWorkspaceId(projectId, userId)).thenReturn(otherWorkspace);

        assertThatThrownBy(() -> projectDocumentApplicationService.listDocumentTrash(projectId, workspaceId, 1, 20))
                .isInstanceOf(BizException.class);
        verify(permissionClient, never()).isWorkspaceAdmin(any(), any());
        verify(projectDocumentMapper, never()).selectTrashByProjectPage(any(IPage.class), any(), any());
    }

    @Test
    void listDocumentRagContext_returnsStorageContextForReindex() {
        UUID documentId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        ProjectDocumentEntity doc = new ProjectDocumentEntity();
        doc.setId(documentId);
        doc.setProjectId(projectId);
        doc.setBucket("rag-bucket");
        doc.setObjectKey("rag-documents/x/y/spec.txt");
        doc.setFileAssetId(assetId);
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(assetId);
        asset.setOriginalFilename("spec.txt");
        asset.setContentType("text/plain");
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);
        when(projectDocumentMapper.selectList(any())).thenReturn(java.util.List.of(doc));
        when(fileAssetMapper.selectById(assetId)).thenReturn(asset);

        java.util.List<com.litetask.infra.dto.response.ProjectDocumentRagContextResponse> ctx =
                projectDocumentApplicationService.listDocumentRagContext(projectId);

        assertThat(ctx).hasSize(1);
        assertThat(ctx.get(0).documentId()).isEqualTo(documentId);
        assertThat(ctx.get(0).bucket()).isEqualTo("rag-bucket");
        assertThat(ctx.get(0).objectKey()).isEqualTo("rag-documents/x/y/spec.txt");
        assertThat(ctx.get(0).filename()).isEqualTo("spec.txt");
        assertThat(ctx.get(0).contentType()).isEqualTo("text/plain");
    }

    @Test
    void listWorkspaceDocumentRagContext_authorizesWorkspaceAdminAndReturnsAllDocuments() {
        // Blocking issue #3: the workspace-scope document context is authorized as workspace OWNER/ADMIN
        // (NOT per-project membership) so a workspace owner who is not a project member can reindex.
        UUID documentId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        ProjectDocumentEntity doc = new ProjectDocumentEntity();
        doc.setId(documentId);
        doc.setProjectId(projectId);
        doc.setWorkspaceId(workspaceId);
        doc.setBucket("rag-bucket");
        doc.setObjectKey("rag-documents/x/y/spec.txt");
        doc.setFileAssetId(assetId);
        FileAssetEntity asset = new FileAssetEntity();
        asset.setId(assetId);
        asset.setOriginalFilename("spec.txt");
        asset.setContentType("text/plain");
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(true);
        when(projectDocumentMapper.selectList(any())).thenReturn(java.util.List.of(doc));
        when(fileAssetMapper.selectById(assetId)).thenReturn(asset);

        com.litetask.infra.dto.response.WorkspaceDocumentRagContextResponse resp =
                projectDocumentApplicationService.listWorkspaceDocumentRagContext(workspaceId);

        assertThat(resp.documents()).hasSize(1);
        assertThat(resp.documents().get(0).documentId()).isEqualTo(documentId);
        assertThat(resp.documents().get(0).projectId()).isEqualTo(projectId);
        assertThat(resp.documents().get(0).bucket()).isEqualTo("rag-bucket");
        assertThat(resp.documents().get(0).filename()).isEqualTo("spec.txt");
        // Authorized as workspace admin - NOT per-project membership.
        verify(permissionClient).isWorkspaceAdmin(workspaceId, userId);
        verify(permissionClient, never()).isProjectMember(any(), any());
    }

    @Test
    void listWorkspaceDocumentRagContext_forbidsNonWorkspaceAdmin() {
        when(permissionClient.isWorkspaceAdmin(workspaceId, userId)).thenReturn(false);

        assertThatThrownBy(() -> projectDocumentApplicationService.listWorkspaceDocumentRagContext(workspaceId))
                .isInstanceOf(BizException.class);
        verify(projectDocumentMapper, never()).selectList(any());
    }

    private ProjectDocumentEntity deletedDoc(UUID documentId, UUID assetId) {
        ProjectDocumentEntity doc = new ProjectDocumentEntity();
        doc.setId(documentId);
        doc.setProjectId(projectId);
        doc.setWorkspaceId(workspaceId);
        doc.setFileAssetId(assetId);
        doc.setTitle("Test Doc");
        doc.setBucket("rag-bucket");
        doc.setObjectKey("rag-documents/x/y/test.pdf");
        doc.setDeleted(true);
        doc.setDeletedAt(NOW);
        doc.setPurgeAfter(PURGE_AFTER);
        doc.setLifecycleVersion(1L);
        // createdBy = the current user so the restore uploader path (requireDocumentManagePermission)
        // admits them; restore tests stub isProjectMember=true for the parent-validity half.
        doc.setCreatedBy(userId);
        return doc;
    }
}
