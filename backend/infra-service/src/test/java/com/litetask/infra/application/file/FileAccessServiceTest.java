package com.litetask.infra.application.file;

import com.litetask.common.core.exception.BizException;
import com.litetask.common.file.StorageProperties;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.domain.file.FileBindingEntity;
import com.litetask.infra.domain.file.FileBindingType;
import com.litetask.infra.domain.permission.CorePermissionClient;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link FileAccessService#checkAccess} authorization, focused on the parent-validity fix (blocking
 * issue #2): the uploader may no longer bypass a deleted parent. isProjectMember / isProjectAdmin /
 * isWorkspaceAdmin / canAccessIssue are assumed to fail-closed (return false) when the parent is
 * soft-deleted, per plan §5.5.
 */
@ExtendWith(MockitoExtension.class)
class FileAccessServiceTest {

    @Mock private FileAssetMapper fileAssetMapper;
    @Mock private FileBindingMapper fileBindingMapper;
    @Mock private CorePermissionClient permissionClient;
    @Mock private com.litetask.common.file.ObjectStorageService objectStorageService;
    @Spy private StorageProperties storageProperties = new StorageProperties();

    @InjectMocks private FileAccessService fileAccessService;

    private final UUID userId = UUID.randomUUID();
    private final UUID uploaderId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID issueId = UUID.randomUUID();

    @Test
    void projectDocument_projectMember_activeParent_allowed() {
        FileAssetEntity asset = asset(null, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding(FileBindingType.PROJECT_DOCUMENT, projectId)));
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(true);

        assertDoesNotThrow(() -> fileAccessService.checkAccess(asset, userId));
    }

    @Test
    void projectDocument_uploader_parentDeleted_denied() {
        // THE FIX: the uploader used to bypass via the unconditional uploader rule. Now the binding
        // check runs first and fails-closed (parent deleted), and there is no uploader bypass for a
        // bound file - so the uploader is denied. The file is trash-only until restored (plan §2.6).
        FileAssetEntity asset = asset(uploaderId, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding(FileBindingType.PROJECT_DOCUMENT, projectId)));
        when(permissionClient.isProjectMember(projectId, uploaderId)).thenReturn(false);
        when(permissionClient.isProjectAdmin(projectId, uploaderId)).thenReturn(false);
        when(permissionClient.isWorkspaceAdmin(workspaceId, uploaderId)).thenReturn(false);

        assertThrows(BizException.class, () -> fileAccessService.checkAccess(asset, uploaderId));
    }

    @Test
    void projectDocument_projectAdmin_notMember_allowed() {
        // An admin (who is not a regular member) may download, per plan §2.6 (uploader or admin).
        FileAssetEntity asset = asset(null, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding(FileBindingType.PROJECT_DOCUMENT, projectId)));
        when(permissionClient.isProjectMember(projectId, userId)).thenReturn(false);
        when(permissionClient.isProjectAdmin(projectId, userId)).thenReturn(true);

        assertDoesNotThrow(() -> fileAccessService.checkAccess(asset, userId));
    }

    @Test
    void issueAttachment_canAccessIssue_allowed() {
        FileAssetEntity asset = asset(null, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding(FileBindingType.ISSUE_ATTACHMENT, issueId)));
        when(permissionClient.canAccessIssue(issueId, userId)).thenReturn(true);

        assertDoesNotThrow(() -> fileAccessService.checkAccess(asset, userId));
    }

    @Test
    void avatar_publiclyReadable() {
        FileAssetEntity asset = asset(null, null, null);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding(FileBindingType.AVATAR, userId)));

        assertDoesNotThrow(() -> fileAccessService.checkAccess(asset, UUID.randomUUID()));
    }

    @Test
    void standalone_uploader_activeParent_allowed() {
        FileAssetEntity asset = asset(uploaderId, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of()); // no binding (standalone upload)
        when(permissionClient.isProjectMember(projectId, uploaderId)).thenReturn(true);

        assertDoesNotThrow(() -> fileAccessService.checkAccess(asset, uploaderId));
    }

    @Test
    void standalone_uploader_parentDeleted_denied() {
        // THE FIX (standalone path): the uploader bypass is now gated on parent-active, so an uploader
        // cannot download their own standalone file once its project was deleted.
        FileAssetEntity asset = asset(uploaderId, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of());
        when(permissionClient.isProjectMember(projectId, uploaderId)).thenReturn(false);
        when(permissionClient.isProjectAdmin(projectId, uploaderId)).thenReturn(false);
        when(permissionClient.isWorkspaceAdmin(workspaceId, uploaderId)).thenReturn(false);

        assertThrows(BizException.class, () -> fileAccessService.checkAccess(asset, uploaderId));
    }

    @Test
    void standalone_nonUploader_denied() {
        FileAssetEntity asset = asset(uploaderId, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of());

        assertThrows(BizException.class, () -> fileAccessService.checkAccess(asset, userId));
    }

    @Test
    void noBinding_noRoleForUploader_projectDeleted_denied() {
        // A file whose bindings were soft-deleted by a parent purge has an active asset only transiently
        // (purge soft-deletes both); but defensively, with no live binding the uploader must still pass
        // the parent-active gate.
        FileAssetEntity asset = asset(uploaderId, projectId, workspaceId);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of());
        when(permissionClient.isProjectMember(projectId, uploaderId)).thenReturn(false);
        when(permissionClient.isProjectAdmin(projectId, uploaderId)).thenReturn(false);
        when(permissionClient.isWorkspaceAdmin(workspaceId, uploaderId)).thenReturn(false);

        assertThrows(BizException.class, () -> fileAccessService.checkAccess(asset, uploaderId));
    }

    // ---- download(): stream vs presigned redirect ----

    @Test
    void largeFile_internalMinio_streamsInsteadOfRedirect() {
        // Docker stack: endpoint is http://minio:9000 and no public endpoint, so a presigned URL
        // would point at a host the browser cannot resolve.
        FileAssetEntity asset = largeAvatar();
        when(objectStorageService.getObject("b", "k")).thenReturn(new java.io.ByteArrayInputStream(new byte[0]));

        DownloadResult result = fileAccessService.download(asset.getId(), userId);

        assertInstanceOf(DownloadResult.StreamDownload.class, result);
        verify(objectStorageService, never()).generatePresignedGetUrl(anyString(), anyString(), any());
    }

    @Test
    void largeFile_publicEndpoint_redirects() {
        storageProperties.getS3().setPublicEndpoint("https://files.example.com");
        FileAssetEntity asset = largeAvatar();
        when(objectStorageService.generatePresignedGetUrl(anyString(), anyString(), any()))
                .thenReturn(java.net.URI.create("https://files.example.com/b/k?sig"));

        DownloadResult result = fileAccessService.download(asset.getId(), userId);

        assertInstanceOf(DownloadResult.PresignedDownload.class, result);
    }

    @Test
    void largeFile_publicEndpoint_redirectNotAllowed_streams() {
        // Inline viewing needs our own headers, so the controller asks for no redirect.
        storageProperties.getS3().setPublicEndpoint("https://files.example.com");
        FileAssetEntity asset = largeAvatar();
        when(objectStorageService.getObject("b", "k")).thenReturn(new java.io.ByteArrayInputStream(new byte[0]));

        DownloadResult result = fileAccessService.download(asset.getId(), userId, false);

        assertInstanceOf(DownloadResult.StreamDownload.class, result);
    }

    /** A 6 MB avatar: avatars are publicly readable, so no permission stubbing is needed. */
    private FileAssetEntity largeAvatar() {
        FileAssetEntity asset = asset(null, null, null);
        asset.setBucket("b");
        asset.setObjectKey("k");
        asset.setOriginalFilename("big.png");
        asset.setContentType("image/png");
        asset.setSizeBytes(6L * 1024 * 1024);
        when(fileAssetMapper.selectById(asset.getId())).thenReturn(asset);
        when(fileBindingMapper.selectList(any())).thenReturn(List.of(binding(FileBindingType.AVATAR, userId)));
        return asset;
    }

    private FileBindingEntity binding(FileBindingType type, UUID targetId) {
        FileBindingEntity b = new FileBindingEntity();
        b.setFileId(UUID.randomUUID());
        b.setTargetType(type.name());
        b.setTargetId(targetId);
        b.setDeleted(false);
        // selectList is stubbed with any() so the wrapper arg is unused; this just documents the shape.
        return b;
    }

    private FileAssetEntity asset(UUID uploadedBy, UUID projectId, UUID workspaceId) {
        FileAssetEntity a = new FileAssetEntity();
        a.setId(UUID.randomUUID());
        a.setUploadedBy(uploadedBy);
        a.setProjectId(projectId);
        a.setWorkspaceId(workspaceId);
        a.setDeleted(false);
        return a;
    }
}
