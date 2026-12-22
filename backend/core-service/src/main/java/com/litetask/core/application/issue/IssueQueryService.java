package com.litetask.core.application.issue;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.domain.comment.IssueCommentEntity;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.issue.*;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.dto.response.IssueActivityResponse;
import com.litetask.core.dto.response.IssueLabelResponse;
import com.litetask.core.dto.response.IssueListItemResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.infrastructure.mapper.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Read-side queries for issues: the paginated, filterable issue list of a project, the activity
 * history of one issue, and the project's issue trash list. All methods are
 * {@code @Transactional(readOnly = true)} and enforce at least project membership via
 * {@link PermissionService}.
 *
 * <p>{@link #getIssuesPage} filters on state/priority/creator/due-date/keyword and on assignee or
 * label (resolved to an issue-id set through the relation tables) and batch-loads the comment counts
 * for the whole page in one query to avoid N+1. {@link #getIssueTrashPage} scopes deleted issues per
 * role: a PROJECT_ADMIN sees every deleted issue in the project, a regular member only their own.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IssueQueryService {

    private final ProjectMapper projectMapper;
    private final IssueMapper issueMapper;
    private final IssueStateMapper issueStateMapper;
    private final IssueLabelMapper issueLabelMapper;
    private final IssueAssigneeMapper issueAssigneeMapper;
    private final IssueLabelRelationMapper issueLabelRelationMapper;
    private final IssueActivityMapper issueActivityMapper;
    private final UserProfileMapper userProfileMapper;
    private final IssueCommentMapper issueCommentMapper;
    private final WorkspaceMapper workspaceMapper;
    private final PermissionService permissionService;
    private final RetentionClock retentionClock;

    /**
     * Pages through the active issues of {@code projectId} applying the given filters and sort. The
     * assignee/label filters resolve to the matching issue-id set via the relation tables; an empty
     * set short-circuits to an empty page. Default sort is {@code updated_at DESC}; supported sort
     * fields are {@code updatedAt}, {@code createdAt}, {@code priority} and {@code dueDate}.
     *
     * @return a page of issue list items (key, state, assignees, labels, comment/attachment counts)
     */
    @Transactional(readOnly = true)
    public PageResult<IssueListItemResponse> getIssuesPage(
            UUID projectId,
            UUID stateId,
            UUID assigneeId,
            UUID labelId,
            String priority,
            String keyword,
            UUID createdBy,
            LocalDate dueBefore,
            LocalDate dueAfter,
            int page,
            int size,
            String sort
    ) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectMember(projectId, currentUser.getUserId());

        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null || Boolean.TRUE.equals(project.getDeleted())) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        Page<IssueEntity> pageParam = new Page<>(page, size);
        QueryWrapper<IssueEntity> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("project_id", projectId);
        queryWrapper.eq("deleted", false);

        if (stateId != null) {
            queryWrapper.eq("state_id", stateId);
        }
        if (priority != null && !priority.trim().isEmpty()) {
            queryWrapper.eq("priority", priority);
        }
        if (createdBy != null) {
            queryWrapper.eq("created_by", createdBy);
        }
        if (dueBefore != null) {
            queryWrapper.le("due_date", dueBefore);
        }
        if (dueAfter != null) {
            queryWrapper.ge("due_date", dueAfter);
        }
        if (keyword != null && !keyword.trim().isEmpty()) {
            String likeKeyword = "%" + keyword.trim() + "%";
            queryWrapper.and(wrapper -> wrapper.like("title", likeKeyword).or().like("description", likeKeyword));
        }

        if (assigneeId != null) {
            List<UUID> issueIdsForAssignee = issueAssigneeMapper.selectList(
                    Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getUserId, assigneeId)
            ).stream().map(IssueAssigneeEntity::getIssueId).toList();
            if (issueIdsForAssignee.isEmpty()) {
                return PageResult.of(Collections.emptyList(), page, size, 0L);
            }
            queryWrapper.in("id", issueIdsForAssignee);
        }
        if (labelId != null) {
            List<UUID> issueIdsForLabel = issueLabelRelationMapper.selectList(
                    Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getLabelId, labelId)
            ).stream().map(IssueLabelRelationEntity::getIssueId).toList();
            if (issueIdsForLabel.isEmpty()) {
                return PageResult.of(Collections.emptyList(), page, size, 0L);
            }
            queryWrapper.in("id", issueIdsForLabel);
        }

        // Apply Sorting
        if (sort != null && !sort.trim().isEmpty()) {
            String[] parts = sort.split(",");
            String field = parts[0];
            boolean isDesc = parts.length > 1 && "desc".equalsIgnoreCase(parts[1]);
            
            String column = switch (field) {
                case "updatedAt" -> "updated_at";
                case "createdAt" -> "created_at";
                case "priority" -> "priority";
                case "dueDate" -> "due_date";
                default -> "updated_at";
            };
            
            if (isDesc) {
                queryWrapper.orderByDesc(column);
            } else {
                queryWrapper.orderByAsc(column);
            }
        } else {
            queryWrapper.orderByDesc("updated_at");
        }

        Page<IssueEntity> issuePage = issueMapper.selectPage(pageParam, queryWrapper);

        // Batch-load comment counts for the whole page to avoid N+1 queries.
        List<UUID> issueIds = issuePage.getRecords().stream().map(IssueEntity::getId).toList();
        Map<UUID, Long> commentCountByIssue = issueIds.isEmpty() ? Map.of()
                : issueCommentMapper.selectList(
                        Wrappers.<IssueCommentEntity>lambdaQuery()
                                .select(IssueCommentEntity::getIssueId)
                                .in(IssueCommentEntity::getIssueId, issueIds))
                  .stream().collect(Collectors.groupingBy(IssueCommentEntity::getIssueId, Collectors.counting()));

        List<IssueListItemResponse> items = issuePage.getRecords().stream().map(issue -> {
            String issueKey = project.getIdentifier() + "-" + issue.getNumber();
            
            IssueStateEntity stateEntity = issueStateMapper.selectById(issue.getStateId());
            IssueListItemResponse.IssueStateVO stateVO = stateEntity == null ? null :
                    new IssueListItemResponse.IssueStateVO(stateEntity.getId(), stateEntity.getName(), stateEntity.getCategory());

            List<IssueAssigneeEntity> assignees = issueAssigneeMapper.selectList(
                    Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getIssueId, issue.getId())
            );
            List<IssueListItemResponse.AssigneeVO> assigneeVOs = assignees.stream().map(a -> {
                String name = getUserDisplayName(a.getUserId());
                return new IssueListItemResponse.AssigneeVO(a.getUserId(), name, null);
            }).toList();

            List<IssueLabelRelationEntity> labelRelations = issueLabelRelationMapper.selectList(
                    Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getIssueId, issue.getId())
            );
            List<IssueLabelResponse> labelResps = labelRelations.stream().map(r -> {
                IssueLabelEntity label = issueLabelMapper.selectById(r.getLabelId());
                return label == null ? null : new IssueLabelResponse(label.getId(), label.getProjectId(), label.getName(), label.getColor());
            }).filter(java.util.Objects::nonNull).toList();

            int commentCount = commentCountByIssue.getOrDefault(issue.getId(), 0L).intValue();
            return new IssueListItemResponse(
                    issue.getId(), issue.getWorkspaceId(), issue.getProjectId(), issue.getNumber(), issueKey,
                    issue.getTitle(), stateVO, issue.getPriority(), assigneeVOs, labelResps,
                    commentCount, issue.getAttachmentCount(), issue.getDueDate(), issue.getCreatedAt(), issue.getUpdatedAt()
            );
        }).toList();

        return PageResult.of(items, page, size, issuePage.getTotal());
    }

    /**
     * Pages through one issue's activity history, newest first. Requires project membership.
     *
     * @param issueId the issue whose activity is listed
     * @return a page of activity items with the actor's display name
     */
    @Transactional(readOnly = true)
    public PageResult<IssueActivityResponse> getIssueActivities(UUID issueId, int page, int size) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = issueMapper.selectById(issueId);
        if (issue == null || Boolean.TRUE.equals(issue.getDeleted())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found");
        }
        permissionService.requireProjectMember(issue.getProjectId(), currentUser.getUserId());

        Page<IssueActivityEntity> pageParam = new Page<>(page, size);
        Page<IssueActivityEntity> activityPage = issueActivityMapper.selectPage(
                pageParam,
                Wrappers.<IssueActivityEntity>lambdaQuery()
                        .eq(IssueActivityEntity::getIssueId, issueId)
                        .orderByDesc(IssueActivityEntity::getCreatedAt)
        );

        List<IssueActivityResponse> items = activityPage.getRecords().stream().map(act -> {
            String actorName = getUserDisplayName(act.getActorId());
            IssueActivityResponse.ActorVO actor = new IssueActivityResponse.ActorVO(act.getActorId(), actorName);
            return new IssueActivityResponse(
                    act.getId(), act.getIssueId(), actor, act.getActivityType(),
                    act.getOldValue(), act.getNewValue(), act.getMetadata(), act.getCreatedAt()
            );
        }).toList();

        return PageResult.of(items, page, size, activityPage.getTotal());
    }

    /**
     * Lists the soft-deleted issues of one project (the trash list), newest-deleted first.
     *
     * <p>Plan §2.6: an issue's creator OR a PROJECT_ADMIN may view the trash. A PROJECT_ADMIN sees
     * every deleted issue in the project; a regular member sees only their OWN (so a member does not
     * see other members' deleted issue titles). The project must be active (a deleted project's trash
     * is not surfaced - restore the project first). Each item carries a derived
     * {@code remainingSeconds} (clamped at 0) and {@code restorable} flag that reflects the time
     * window AND the parent workspace still being active, so expired / orphaned rows show as not
     * restorable.
     */
    @Transactional(readOnly = true)
    public PageResult<TrashItemResponse> getIssueTrashPage(UUID projectId, int page, int size) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectMember(projectId, currentUser.getUserId());

        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null || Boolean.TRUE.equals(project.getDeleted())) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }
        // selectById uses @TableLogic, so a soft-deleted workspace resolves to null. The trash list
        // is still returned but every item is marked not restorable when the workspace is gone.
        boolean workspaceActive = workspaceMapper.selectById(project.getWorkspaceId()) != null;

        // An admin sees all deleted issues; a regular member sees only the ones they created.
        boolean isAdmin = permissionService.isProjectAdmin(projectId, currentUser.getUserId());
        UUID creatorFilter = isAdmin ? null : currentUser.getUserId();

        Page<IssueEntity> pageParam = new Page<>(page, size);
        IPage<IssueEntity> trashPage = issueMapper.selectTrashPage(pageParam, projectId, creatorFilter);

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(issue -> {
            long remainingSeconds = issue.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, issue.getPurgeAfter()).toSeconds());
            boolean restorable = issue.getPurgeAfter() != null
                    && retentionClock.isRestorable(issue.getPurgeAfter())
                    && workspaceActive;
            return new TrashItemResponse(
                    "ISSUE",
                    issue.getId(),
                    issue.getTitle(),
                    issue.getWorkspaceId(),
                    issue.getProjectId(),
                    issue.getProjectId(),
                    issue.getDeletedBy(),
                    issue.getDeletedAt(),
                    issue.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    private String getUserDisplayName(UUID userId) {
        UserProfileEntity profile = userProfileMapper.selectById(userId);
        if (profile != null && profile.getDisplayName() != null) {
            return profile.getDisplayName();
        }
        return userId.toString();
    }

    private CurrentUser getCurrentUser() {
        CurrentUser currentUser = UserContextHolder.get();
        if (currentUser == null || currentUser.getUserId() == null) {
            throw new BizException(CoreErrorCode.UNAUTHORIZED);
        }
        return currentUser;
    }
}
