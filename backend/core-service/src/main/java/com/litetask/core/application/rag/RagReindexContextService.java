package com.litetask.core.application.rag;

import com.litetask.common.security.UserContextHolder;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.domain.comment.IssueCommentEntity;
import com.litetask.core.domain.issue.IssueAssigneeEntity;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.domain.issue.IssueLabelEntity;
import com.litetask.core.domain.issue.IssueLabelRelationEntity;
import com.litetask.core.domain.issue.IssueStateEntity;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.dto.response.WorkspaceReindexContextResponse;
import com.litetask.core.dto.response.WorkspaceReindexContextResponse.CommentRagContext;
import com.litetask.core.dto.response.WorkspaceReindexContextResponse.IssueRagContext;
import com.litetask.core.dto.response.WorkspaceReindexContextResponse.ProjectReindexContext;
import com.litetask.core.infrastructure.mapper.IssueAssigneeMapper;
import com.litetask.core.infrastructure.mapper.IssueCommentMapper;
import com.litetask.core.infrastructure.mapper.IssueLabelMapper;
import com.litetask.core.infrastructure.mapper.IssueLabelRelationMapper;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import com.litetask.core.infrastructure.mapper.IssueStateMapper;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.UserProfileMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Builds the workspace-scope RAG reindex context (plan §10.3, blocking issue #3). Called by ai-service
 * on {@code workspace.restored} to rebuild every project's RAG. The caller is authorized ONCE as the
 * workspace OWNER/ADMIN (the user who restored the workspace) - this bypasses the per-project
 * {@code requireProjectMember} wall that otherwise blocks a workspace owner who is not a member of
 * every project (plan §2.6: a workspace OWNER/ADMIN may view/reindex a project).
 *
 * <p>Returns the FULL Issue and Comment RAG context (content, not just ids), so ai-service indexes
 * directly via {@code indexIssueContext}/{@code indexCommentContext} WITHOUT calling the
 * membership-gated per-issue detail endpoint (which 403s for a non-member workspace owner). This is
 * the residual fix for blocking issue #3: the prior version returned only ids, but {@code indexIssue}
 * still fetched content via the membership-gated endpoint and failed for non-member projects.
 *
 * <p>This is an INTERNAL service-to-service path (no gateway route), distinct from the user-facing
 * {@code PermissionService.requireProjectMember}. It does NOT broaden user-facing read access.
 *
 * <p>Queries use explicit {@code @Select} SQL (not lambda wrappers) so the service is unit-testable
 * without a MyBatis-Plus lambda cache; each query filters {@code deleted_at IS NULL} explicitly.
 */
@Service
@RequiredArgsConstructor
public class RagReindexContextService {

    private final PermissionService permissionService;
    private final ProjectMapper projectMapper;
    private final IssueMapper issueMapper;
    private final IssueCommentMapper issueCommentMapper;
    private final IssueStateMapper issueStateMapper;
    private final IssueAssigneeMapper issueAssigneeMapper;
    private final IssueLabelRelationMapper issueLabelRelationMapper;
    private final IssueLabelMapper issueLabelMapper;
    private final UserProfileMapper userProfileMapper;

    /**
     * Builds the workspace-scope RAG reindex context: every active project of the workspace with its
     * active issues (content, state name, assignees, labels) and comments, grouped per project.
     * Authorizes the caller once as WORKSPACE OWNER/ADMIN (see class docs) and keeps the query count
     * bounded by batching the state/assignee/label/comment/user lookups.
     *
     * @param workspaceId the workspace to reindex
     * @return the per-project issue/comment context (an empty list when the workspace has no active
     *         projects)
     * @throws com.litetask.common.core.exception.BizException FORBIDDEN when the caller is not the
     *         workspace OWNER/ADMIN or the workspace is soft-deleted
     */
    public WorkspaceReindexContextResponse getWorkspaceReindexContext(UUID workspaceId) {
        UUID userId = UserContextHolder.get().getUserId();
        // Fail-closes (FORBIDDEN) if the workspace is soft-deleted or the caller is not its OWNER/ADMIN.
        // The workspace is active here because this runs on workspace.restored (after the restore commit).
        permissionService.requireWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN);

        List<ProjectEntity> projects = projectMapper.selectActiveByWorkspace(workspaceId);
        if (projects.isEmpty()) {
            return new WorkspaceReindexContextResponse(List.of());
        }
        Map<UUID, ProjectEntity> projectById = projects.stream()
                .collect(Collectors.toMap(ProjectEntity::getId, p -> p));
        List<UUID> projectIds = new ArrayList<>(projectById.keySet());

        // Active issues for all the workspace's projects in one query.
        List<IssueEntity> issues = issueMapper.selectActiveByProjectIds(projectIds);
        List<UUID> issueIds = issues.stream().map(IssueEntity::getId).toList();

        // State names (one batched query over the distinct state ids).
        Map<UUID, String> stateNameById = batchStateNames(issues);

        // Assignees per issue + label ids per issue (one batched query each).
        Map<UUID, List<UUID>> assigneesByIssue = issueIds.isEmpty() ? Map.of()
                : issueAssigneeMapper.selectByIssueIds(issueIds).stream()
                .collect(Collectors.groupingBy(IssueAssigneeEntity::getIssueId,
                        Collectors.mapping(IssueAssigneeEntity::getUserId, Collectors.toList())));
        Map<UUID, List<UUID>> labelIdsByIssue = issueIds.isEmpty() ? Map.of()
                : issueLabelRelationMapper.selectByIssueIds(issueIds).stream()
                .collect(Collectors.groupingBy(IssueLabelRelationEntity::getIssueId,
                        Collectors.mapping(IssueLabelRelationEntity::getLabelId, Collectors.toList())));

        // Label names (one batched query over the distinct label ids).
        List<UUID> labelIds = labelIdsByIssue.values().stream().flatMap(List::stream).distinct().toList();
        Map<UUID, String> labelNameById = labelIds.isEmpty() ? Map.of()
                : issueLabelMapper.selectActiveByIds(labelIds).stream()
                .collect(Collectors.toMap(IssueLabelEntity::getId, IssueLabelEntity::getName));

        // Active comments for all those issues in one query.
        List<IssueCommentEntity> comments = issueIds.isEmpty() ? List.of()
                : issueCommentMapper.selectActiveByIssueIds(issueIds);

        // Display names for assignees + comment authors (one batched query over the distinct user ids).
        Set<UUID> userIds = new HashSet<>();
        assigneesByIssue.values().forEach(userIds::addAll);
        comments.stream().map(IssueCommentEntity::getCreatedBy).filter(Objects::nonNull).forEach(userIds::add);
        Map<UUID, String> displayNameByUserId = userIds.isEmpty() ? Map.of()
                : userProfileMapper.selectByUserIds(new ArrayList<>(userIds)).stream()
                .collect(Collectors.toMap(UserProfileEntity::getUserId, UserProfileEntity::getDisplayName));

        // issueKey + title per issue (for comments).
        Map<UUID, String> issueKeyById = issues.stream()
                .collect(Collectors.toMap(IssueEntity::getId, i -> issueKey(projectById.get(i.getProjectId()), i)));
        Map<UUID, String> issueTitleById = issues.stream()
                .collect(Collectors.toMap(IssueEntity::getId, IssueEntity::getTitle));

        // Assemble the full Issue RAG contexts.
        List<IssueRagContext> issueContexts = issues.stream().map(i -> {
            ProjectEntity p = projectById.get(i.getProjectId());
            String identifier = p != null ? p.getIdentifier() : null;
            List<String> assigneeNames = assigneesByIssue.getOrDefault(i.getId(), List.of()).stream()
                    .map(u -> displayNameByUserId.getOrDefault(u, u.toString()))
                    .toList();
            List<String> labelNames = labelIdsByIssue.getOrDefault(i.getId(), List.of()).stream()
                    .map(labelNameById::get).filter(Objects::nonNull).toList();
            return new IssueRagContext(i.getId(), i.getWorkspaceId(), i.getProjectId(), identifier,
                    i.getNumber(), issueKey(p, i), i.getTitle(), i.getDescription(),
                    stateNameById.get(i.getStateId()), i.getPriority(), assigneeNames, labelNames);
        }).toList();

        // Assemble the full Comment RAG contexts.
        List<CommentRagContext> commentContexts = comments.stream().map(c -> new CommentRagContext(
                c.getId(), c.getIssueId(), c.getWorkspaceId(), c.getProjectId(),
                issueKeyById.get(c.getIssueId()), issueTitleById.get(c.getIssueId()),
                c.getCreatedBy() == null ? null
                        : displayNameByUserId.getOrDefault(c.getCreatedBy(), c.getCreatedBy().toString()),
                c.getContent(), c.getCreatedAt())).toList();

        // Group by project for the per-project dispatch.
        Map<UUID, List<IssueRagContext>> issuesByProject = issueContexts.stream()
                .collect(Collectors.groupingBy(IssueRagContext::projectId));
        Map<UUID, List<CommentRagContext>> commentsByProject = commentContexts.stream()
                .collect(Collectors.groupingBy(CommentRagContext::projectId));

        List<ProjectReindexContext> result = projects.stream().map(p -> new ProjectReindexContext(
                p.getId(), p.getWorkspaceId(), p.getIdentifier(),
                issuesByProject.getOrDefault(p.getId(), List.of()),
                commentsByProject.getOrDefault(p.getId(), List.of())
        )).toList();
        return new WorkspaceReindexContextResponse(result);
    }

    private Map<UUID, String> batchStateNames(List<IssueEntity> issues) {
        List<UUID> stateIds = issues.stream().map(IssueEntity::getStateId)
                .filter(Objects::nonNull).distinct().toList();
        if (stateIds.isEmpty()) {
            return Map.of();
        }
        return issueStateMapper.selectActiveByIds(stateIds).stream()
                .collect(Collectors.toMap(IssueStateEntity::getId, IssueStateEntity::getName));
    }

    /** issueKey = project.identifier + "-" + issue.number (null if either is missing). */
    private static String issueKey(ProjectEntity project, IssueEntity issue) {
        if (project == null || project.getIdentifier() == null || issue.getNumber() == null) {
            return null;
        }
        return project.getIdentifier() + "-" + issue.getNumber();
    }
}
