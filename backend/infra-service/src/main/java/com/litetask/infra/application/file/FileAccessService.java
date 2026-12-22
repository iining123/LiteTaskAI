package com.litetask.infra.application.file;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import com.litetask.infra.application.file.DownloadResult.PresignedDownload;
import com.litetask.infra.application.file.DownloadResult.StreamDownload;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.domain.file.FileBindingEntity;
import com.litetask.infra.domain.file.FileBindingType;
import com.litetask.infra.domain.permission.CorePermissionClient;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Permission-aware download access for stored file assets.
 *
 * <p>Resolves a {@link FileAssetEntity} by id and serves it from object storage: files are
 * streamed through infra-service ({@link DownloadResult.StreamDownload}); files over 5&nbsp;MB are
 * redirected to a short-lived presigned URL ({@link DownloadResult.PresignedDownload}) only when
 * browsers can reach the object store.
 * Every read is authorized by {@link #checkAccess(FileAssetEntity, UUID)}, which re-checks the
 * file's live bindings against the bound project/workspace/issue and fails closed when the parent
 * is soft-deleted.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileAccessService {

    private final FileAssetMapper fileAssetMapper;
    private final FileBindingMapper fileBindingMapper;
    private final CorePermissionClient permissionClient;
    private final ObjectStorageService objectStorageService;
    private final StorageProperties storageProperties;

    private static final long STREAM_MAX_SIZE = 5 * 1024 * 1024L; // 5 MB

    /** {@link #download(UUID, UUID, boolean)} allowing a redirect for large files. */
    public DownloadResult download(UUID fileId, UUID userId) {
        return download(fileId, userId, true);
    }

    /**
     * Downloads a file by id for the given user.
     *
     * <p>Re-checks access against the file's live bindings ({@link #checkAccess}) before serving
     * anything. Files over 5&nbsp;MB are served as a one-hour presigned URL only when
     * {@code allowRedirect} is set and the object store is reachable by browsers
     * ({@link StorageProperties#presignedUrlsReachableByClients()}); otherwise every file is
     * streamed through the service. In the Docker stack MinIO is addressed as
     * {@code http://minio:9000}, which a browser cannot resolve, so redirecting there would break.
     *
     * @param fileId        the file asset id
     * @param userId        the requesting user
     * @param allowRedirect whether the caller can follow a redirect to the object store
     * @return the download outcome for the controller to serve
     * @throws BizException if the file is missing or deleted, or the user is not permitted
     */
    public DownloadResult download(UUID fileId, UUID userId, boolean allowRedirect) {
        FileAssetEntity asset = fileAssetMapper.selectById(fileId);
        if (asset == null || asset.getDeleted()) {
            throw new BizException(InfraErrorCode.FILE_NOT_FOUND, "File not found");
        }

        checkAccess(asset, userId);

        if (allowRedirect
                && asset.getSizeBytes() > STREAM_MAX_SIZE
                && storageProperties.presignedUrlsReachableByClients()) {
            URI presignedUrl = objectStorageService.generatePresignedGetUrl(
                    asset.getBucket(), asset.getObjectKey(), Duration.ofHours(1));
            return new PresignedDownload(presignedUrl);
        } else {
            InputStream stream = objectStorageService.getObject(asset.getBucket(), asset.getObjectKey());
            return new StreamDownload(stream, asset.getOriginalFilename(), asset.getContentType(), asset.getSizeBytes());
        }
    }

    /**
     * Checks whether {@code userId} may read the given asset, re-evaluating the file's live
     * {@link FileBindingEntity} bindings rather than trusting stored metadata.
     *
     * <p>Fail-closed: a binding only authorizes when its parent is still active — the Core
     * permission checks return {@code false} for a soft-deleted project/workspace/issue — and a
     * file with no live binding is reachable only by its uploader, and only while that parent is
     * active.
     *
     * @param asset the file asset to authorize
     * @param userId the requesting user
     * @throws BizException with {@code FORBIDDEN} when neither a binding nor the uploader path
     *         authorizes the caller
     */
    public void checkAccess(FileAssetEntity asset, UUID userId) {
        List<FileBindingEntity> bindings = fileBindingMapper.selectList(
                Wrappers.<FileBindingEntity>lambdaQuery()
                        .eq(FileBindingEntity::getFileId, asset.getId())
                        .eq(FileBindingEntity::getDeleted, false));

        // 1. A live binding to an ACTIVE parent authorizes the caller: a project member/admin (or
        //    workspace admin) for a document, an issue participant for an attachment, anyone for an
        //    avatar/icon. isProjectMember / isProjectAdmin / isWorkspaceAdmin / canAccessIssue all
        //    fail-closed when the parent is soft-deleted (plan §5.5), so a file under a deleted
        //    project/workspace/issue is not reachable this way.
        for (FileBindingEntity binding : bindings) {
            FileBindingType type = FileBindingType.valueOf(binding.getTargetType());
            switch (type) {
                case PROJECT_DOCUMENT -> {
                    if (canAccessProject(binding.getTargetId(), asset.getWorkspaceId(), userId)) {
                        return;
                    }
                }
                case ISSUE_ATTACHMENT -> {
                    if (permissionClient.canAccessIssue(binding.getTargetId(), userId)) {
                        return;
                    }
                }
                case AVATAR, ICON -> {
                    return; // publicly readable by authenticated users
                }
            }
        }

        // 2. No live binding authorized the caller. A standalone upload (no binding) is reachable only
        //    by its uploader, and only while its parent project/workspace is still active - a file
        //    whose parent was soft-deleted (or purged) is trash-only until restored (plan §2.6: parent
        //    must be valid). The previous UNCONDITIONAL uploader bypass let an uploader download a
        //    bound file whose parent had been deleted; that path is gone (a bound file is decided by
        //    the binding check above, which enforces parent validity).
        if (bindings.isEmpty() && userId.equals(asset.getUploadedBy()) && isUploaderParentActive(asset, userId)) {
            return;
        }

        throw new BizException(InfraErrorCode.FORBIDDEN, "No permission to access this file");
    }

    /** Project member, project admin, or workspace admin of an ACTIVE project (all fail-closed on a soft-deleted parent - plan §5.5). */
    private boolean canAccessProject(UUID projectId, UUID workspaceId, UUID userId) {
        if (permissionClient.isProjectMember(projectId, userId)) {
            return true;
        }
        if (permissionClient.isProjectAdmin(projectId, userId)) {
            return true;
        }
        return workspaceId != null && permissionClient.isWorkspaceAdmin(workspaceId, userId);
    }

    /**
     * For the uploader (who holds a role in the parent they uploaded into), the membership / admin
     * checks double as a parent-active check - all fail-closed on a deleted parent. A file with no
     * project/workspace has no business parent to invalidate.
     */
    private boolean isUploaderParentActive(FileAssetEntity asset, UUID userId) {
        if (asset.getProjectId() != null) {
            return canAccessProject(asset.getProjectId(), asset.getWorkspaceId(), userId);
        }
        if (asset.getWorkspaceId() != null) {
            return permissionClient.isWorkspaceAdmin(asset.getWorkspaceId(), userId);
        }
        return true;
    }
}
