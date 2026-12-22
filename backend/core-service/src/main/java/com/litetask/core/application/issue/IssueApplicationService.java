package com.litetask.core.application.issue;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.comment.SubscriberService;
import com.litetask.core.domain.comment.IssueCommentEntity;
import com.litetask.core.domain.comment.SubscribeSource;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.issue.*;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.dto.event.IssueEventPayload;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.CreateIssueRequest;
import com.litetask.core.dto.request.UpdateIssueRequest;
import com.litetask.core.dto.request.CreateIssueStateRequest;
import com.litetask.core.dto.request.UpdateIssueStateRequest;
import com.litetask.core.dto.request.CreateIssueLabelRequest;
import com.litetask.core.dto.request.UpdateIssueLabelRequest;
import com.litetask.core.dto.response.IssueDetailResponse;
import com.litetask.core.dto.response.IssueActivityResponse;
import com.litetask.core.dto.response.IssueLabelResponse;
import com.litetask.core.dto.response.IssueStateResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.infrastructure.mapper.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Application service for the issue lifecycle and for issue state/label definitions, including their
 * trash/restore flows. The write path is the single place that mints issue numbers, logs activity,
 * auto-subscribes users, and publishes outbox events.
 *
 * <p>All mutating methods are {@code @Transactional} and permission-gated through
 * {@link PermissionService}: general mutations require PROJECT_ADMIN or DEVELOPER; the
 * delete/restore/trash paths additionally let the resource creator act (an issue creator may delete
 * or restore their own issue), while state/label delete/restore/trash are PROJECT_ADMIN-only.
 * Soft deletion and restore are stamped from {@link RetentionClock} ({@code deleted_at},
 * {@code purge_after}) and respect the 30-day restore window; the conditional mapper SQL closes the
 * delete-vs-restore race under {@code FOR UPDATE} locks, and repeat deletes are idempotent no-ops.
 *
 * <p>Changes publish outbox events through {@link OutboxEventPublisher}: {@code issue.created/
 * updated/deleted/restored}, {@code issue.state.changed}, {@code issue.assigned},
 * {@code notification.issue.*}, {@code issue_state.*}/{@code issue_label.*} lifecycle events, and
 * the RAG routing keys {@code rag.issue.index}/{@code rag.issue.delete} consumed by ai-service.
 * Issue numbers are minted concurrency-safely by bumping {@code project.issue_number_counter} on the
 * {@code FOR UPDATE}-locked project row within the same transaction.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IssueApplicationService {

    private final ProjectMapper projectMapper;
    private final IssueMapper issueMapper;
    private final IssueStateMapper issueStateMapper;
    private final IssueLabelMapper issueLabelMapper;
    private final IssueAssigneeMapper issueAssigneeMapper;
    private final IssueLabelRelationMapper issueLabelRelationMapper;
    private final IssueActivityMapper issueActivityMapper;
    private final UserProfileMapper userProfileMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final PermissionService permissionService;
    private final OutboxEventPublisher outboxEventPublisher;
    private final SubscriberService subscriberService;
    private final IssueCommentMapper issueCommentMapper;
    private final WorkspaceMapper workspaceMapper;
    private final RetentionClock retentionClock;

    /**
     * Creates a new issue in {@code projectId}.
     *
     * <p>Mints the issue number by bumping the project's {@code issue_number_counter} on the locked
     * project row (concurrency-safe numbering), defaults the state to the project's default state
     * when none is supplied, validates the date range and that every assignee/label belongs to the
     * project, then auto-subscribes the creator and assignees. Logs a {@code CREATED} activity row
     * and publishes {@code issue.created}, {@code rag.issue.index} and (when assignees exist)
     * {@code notification.issue.assigned} via the outbox.
     *
     * @return the created issue detail
     * @throws BizException if the caller lacks PROJECT_ADMIN/DEVELOPER, the project is missing or
     *                      deleted, no default state is configured, or an assignee/label is invalid
     */
    @Transactional
    public IssueDetailResponse createIssue(UUID projectId, CreateIssueRequest request) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectRole(projectId, currentUser.getUserId(), ProjectRole.PROJECT_ADMIN, ProjectRole.DEVELOPER);

        ProjectEntity project = projectMapper.selectByIdForUpdate(projectId);
        if (project == null || Boolean.TRUE.equals(project.getDeleted())) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        // Concurrency-safe number generation
        int number = project.getIssueNumberCounter() + 1;
        project.setIssueNumberCounter(number);
        projectMapper.updateById(project);

        UUID stateId = request.stateId();
        if (stateId == null) {
            IssueStateEntity defaultState = issueStateMapper.selectOne(
                    Wrappers.<IssueStateEntity>lambdaQuery()
                            .eq(IssueStateEntity::getProjectId, projectId)
                            .eq(IssueStateEntity::getIsDefault, true)
            );
            if (defaultState == null) {
                throw new BizException(CoreErrorCode.BAD_REQUEST, "No default state configured for this project");
            }
            stateId = defaultState.getId();
        } else {
            IssueStateEntity state = issueStateMapper.selectById(stateId);
            if (state == null || !state.getProjectId().equals(projectId)) {
                throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue state not found in this project");
            }
        }

        validateDateRange(request.startDate(), request.dueDate());

        IssueEntity issue = new IssueEntity();
        issue.setId(UUID.randomUUID());
        issue.setWorkspaceId(project.getWorkspaceId());
        issue.setProjectId(projectId);
        issue.setNumber(number);
        issue.setTitle(requireText(request.title(), "Title"));
        issue.setDescription(request.description());
        issue.setStateId(stateId);
        issue.setPriority(request.priority() != null ? request.priority() : "MEDIUM");
        issue.setStartDate(request.startDate());
        issue.setDueDate(request.dueDate());
        issue.setCreatedBy(currentUser.getUserId());
        issue.setDeleted(false);
        issueMapper.insert(issue);

        // Assignees (deduplicated to avoid unique-constraint violations on issue_assignees)
        List<UUID> assigneeIds = distinctIds(request.assigneeIds());
        for (UUID userId : assigneeIds) {
            validateProjectMember(projectId, userId);
            IssueAssigneeEntity assignee = new IssueAssigneeEntity();
            assignee.setId(UUID.randomUUID());
            assignee.setIssueId(issue.getId());
            assignee.setUserId(userId);
            issueAssigneeMapper.insert(assignee);
        }

        // Labels (deduplicated to avoid unique-constraint violations on issue_label_relations)
        List<UUID> labelIds = distinctIds(request.labelIds());
        for (UUID labelId : labelIds) {
            validateLabelInProject(projectId, labelId);
            IssueLabelRelationEntity relation = new IssueLabelRelationEntity();
            relation.setId(UUID.randomUUID());
            relation.setIssueId(issue.getId());
            relation.setLabelId(labelId);
            issueLabelRelationMapper.insert(relation);
        }

        // Auto-subscribe the creator and assignees to the new issue.
        subscriberService.subscribe(issue.getId(), currentUser.getUserId(), SubscribeSource.CREATOR);
        subscriberService.subscribeMany(issue.getId(), assigneeIds, SubscribeSource.ASSIGNEE);

        // Log Activity
        logActivity(issue.getId(), currentUser.getUserId(), "CREATED", null, issue.getTitle(), null);

        // Outbox Events
        IssueEventPayload payload = new IssueEventPayload(
                issue.getId(),
                issue.getWorkspaceId(),
                projectId,
                currentUser.getUserId(),
                issue.getTitle(),
                issue.getPriority(),
                issue.getStateId(),
                null,
                issue.getStateId(),
                assigneeIds,
                labelIds
        );
        outboxEventPublisher.publishEvent("issue.created", payload);
        outboxEventPublisher.publishEvent("rag.issue.index", payload);

        if (!assigneeIds.isEmpty()) {
            outboxEventPublisher.publishEvent("notification.issue.assigned", payload);
        }

        return getIssueDetail(issue.getId());
    }

    /**
     * Applies the patch in {@code request} to the issue. Only changed fields are written; each
     * changed field logs its own {@code *_CHANGED} activity row. The {@code issue.updated} and
     * {@code rag.issue.index} outbox events are published only when at least one field changed.
     *
     * @return the updated issue detail
     */
    @Transactional
    public IssueDetailResponse updateIssue(UUID issueId, UpdateIssueRequest request) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = issueMapper.selectById(issueId);
        if (issue == null || Boolean.TRUE.equals(issue.getDeleted())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found");
        }
        permissionService.requireProjectRole(issue.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN, ProjectRole.DEVELOPER);

        boolean updated = false;

        if (request.title() != null && !request.title().equals(issue.getTitle())) {
            String title = requireText(request.title(), "Title");
            logActivity(issueId, currentUser.getUserId(), "TITLE_CHANGED", issue.getTitle(), title, null);
            issue.setTitle(title);
            updated = true;
        }

        if (request.description() != null && !request.description().equals(issue.getDescription())) {
            logActivity(issueId, currentUser.getUserId(), "DESCRIPTION_CHANGED", issue.getDescription(), request.description(), null);
            issue.setDescription(request.description());
            updated = true;
        }

        if (request.priority() != null && !request.priority().equals(issue.getPriority())) {
            logActivity(issueId, currentUser.getUserId(), "PRIORITY_CHANGED", issue.getPriority(), request.priority(), null);
            issue.setPriority(request.priority());
            updated = true;
        }

        if (request.startDate() != null && !request.startDate().equals(issue.getStartDate())) {
            logActivity(issueId, currentUser.getUserId(), "START_DATE_CHANGED", 
                    issue.getStartDate() != null ? issue.getStartDate().toString() : null, 
                    request.startDate().toString(), null);
            issue.setStartDate(request.startDate());
            updated = true;
        }

        if (request.dueDate() != null && !request.dueDate().equals(issue.getDueDate())) {
            logActivity(issueId, currentUser.getUserId(), "DUE_DATE_CHANGED", 
                    issue.getDueDate() != null ? issue.getDueDate().toString() : null, 
                    request.dueDate().toString(), null);
            issue.setDueDate(request.dueDate());
            updated = true;
        }

        // Guard cross-field invariant now that start/due may have been patched
        validateDateRange(issue.getStartDate(), issue.getDueDate());

        if (updated) {
            issueMapper.updateById(issue);

            // Fetch assignees and labels for payload
            List<UUID> assigneeIds = issueAssigneeMapper.selectList(
                    Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getIssueId, issueId)
            ).stream().map(IssueAssigneeEntity::getUserId).toList();

            List<UUID> labelIds = issueLabelRelationMapper.selectList(
                    Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getIssueId, issueId)
            ).stream().map(IssueLabelRelationEntity::getLabelId).toList();

            IssueEventPayload payload = new IssueEventPayload(
                    issue.getId(),
                    issue.getWorkspaceId(),
                    issue.getProjectId(),
                    currentUser.getUserId(),
                    issue.getTitle(),
                    issue.getPriority(),
                    issue.getStateId(),
                    null,
                    issue.getStateId(),
                    assigneeIds,
                    labelIds
            );
            outboxEventPublisher.publishEvent("issue.updated", payload);
            outboxEventPublisher.publishEvent("rag.issue.index", payload);
        }

        return getIssueDetail(issueId);
    }

    /**
     * Soft-deletes the issue, stamping {@code deleted_at}/{@code purge_after} from
     * {@link RetentionClock}. The caller must be the issue creator or a PROJECT_ADMIN. A repeat or
     * concurrent delete is an idempotent no-op (no activity and no outbox events). Logs a
     * {@code DELETED} activity row and publishes {@code issue.deleted} (lifecycle) and
     * {@code rag.issue.delete}.
     */
    @Transactional
    public void deleteIssue(UUID issueId) {
        CurrentUser currentUser = getCurrentUser();
        // Lock the ACTIVE row. selectActiveByIdForUpdate returns null when the issue is already
        // soft-deleted (or missing): a repeat delete is idempotent - it returns without refreshing
        // deleted_at, without extending purge_after, and without re-publishing lifecycle/RAG events.
        IssueEntity issue = issueMapper.selectActiveByIdForUpdate(issueId);
        if (issue == null) {
            return;
        }

        // Only project ADMIN or the creator of the issue can delete it
        if (!currentUser.getUserId().equals(issue.getCreatedBy())) {
            permissionService.requireProjectRole(issue.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);
        }

        // Single controllable time source for both the lifecycle timestamps (TIMESTAMPTZ) and the
        // audit updated_at (TIMESTAMP), so a test can freeze time once and assert both together.
        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();

        // Explicit conditional soft delete (NOT BaseMapper.deleteById): writes deleted_at /
        // deleted_by / purge_after / lifecycle_version AND flips the legacy boolean deleted. The
        // WHERE deleted_at IS NULL guard makes a concurrent repeat delete a no-op (0 rows).
        int updated = issueMapper.softDeleteById(issueId, currentUser.getUserId(), deletedAt, purgeAfter, updatedAt);
        if (updated == 0) {
            // Lost a delete race (another transaction soft-deleted it first); nothing to publish.
            return;
        }

        logActivity(issueId, currentUser.getUserId(), "DELETED", issue.getTitle(), null, null);

        // Lifecycle event (unified ResourceLifecycleEventPayload; OutboxEventPublisher maps it to
        // aggregateType="Issue", never "Unknown"). rag.issue.delete stays an IssueEventPayload so
        // ai-service's existing RagIndexConsumer can delete the issue vector.
        outboxEventPublisher.publishEvent("issue.deleted",
                issueLifecyclePayload(issue, currentUser.getUserId(), "DELETED", deletedAt, purgeAfter));
        outboxEventPublisher.publishEvent("rag.issue.delete", issueRagPayload(issue, currentUser.getUserId()));
    }

    /**
     * Restores a soft-deleted issue within its 30-day window.
     *
     * <p>Rules (plan §5.3 / task card B): restore is allowed only when {@code now < purge_after},
     * the parent Project and Workspace are both still active, and the caller is the issue creator
     * or a PROJECT_ADMIN. The expiry check is enforced twice - once in service code (to surface
     * {@code RESOURCE_RESTORE_EXPIRED} as HTTP 410) and once inside the conditional restore SQL
     * (to close the restore-vs-expiry race under the {@code FOR UPDATE} lock).
     */
    @Transactional
    public IssueDetailResponse restoreIssue(UUID issueId) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = issueMapper.selectDeletedByIdForUpdate(issueId);
        if (issue == null) {
            // Not soft-deleted (active or missing): nothing to restore.
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found in trash");
        }

        // Expiry: now >= purge_after -> HTTP 410 (HttpStatusAware -> HttpStatus.GONE), not 410xxx prefix.
        if (!retentionClock.isRestorable(issue.getPurgeAfter())) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        // Parent validity: an issue under a deleted project/workspace cannot be restored until the
        // parent is restored first. selectById uses @TableLogic, so a soft-deleted parent is null.
        if (projectMapper.selectById(issue.getProjectId()) == null) {
            throw new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED, "Project is deleted; restore the project first");
        }
        if (workspaceMapper.selectById(issue.getWorkspaceId()) == null) {
            throw new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED, "Workspace is deleted; restore the workspace first");
        }

        // Permission: creator OR PROJECT_ADMIN. The project is active (checked above), so the role
        // lookup succeeds for real members.
        if (!currentUser.getUserId().equals(issue.getCreatedBy())) {
            permissionService.requireProjectRole(issue.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);
        }

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = issueMapper.restoreById(issueId, now, updatedAt);
        if (restored == 0) {
            // Race: the purge deadline elapsed between the service-level check and this write.
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        // RESTORED is a new activity_type VARCHAR(64) / Java String value (NOT an enum migration).
        logActivity(issueId, currentUser.getUserId(), "RESTORED", null, issue.getTitle(), null);

        // Lifecycle restored event + RAG reindex (rag.issue.index reuses the existing
        // IssueEventPayload so ai-service's RagIndexConsumer re-indexes the restored issue).
        outboxEventPublisher.publishEvent("issue.restored",
                issueLifecyclePayload(issue, currentUser.getUserId(), "RESTORED", null, null));
        outboxEventPublisher.publishEvent("rag.issue.index", issueRagPayload(issue, currentUser.getUserId()));

        return getIssueDetail(issueId);
    }

    /**
     * Builds the unified lifecycle payload for an issue delete/restore. {@code lifecycleVersion}
     * is the post-operation value (the SQL bumps it by 1), so consumers can order events.
     */
    private ResourceLifecycleEventPayload issueLifecyclePayload(IssueEntity issue, UUID actorId,
                                                                String operation, Instant deletedAt, Instant purgeAfter) {
        return new ResourceLifecycleEventPayload(
                "Issue",
                issue.getId(),
                issue.getWorkspaceId(),
                issue.getProjectId(),
                issue.getProjectId(),
                actorId,
                operation,
                issue.getLifecycleVersion() + 1,
                deletedAt,
                purgeAfter
        );
    }

    /**
     * Builds the IssueEventPayload used by the existing rag.issue.delete / rag.issue.index routing
     * keys (consumed by ai-service's RagIndexConsumer). Empty assignee/label lists on delete; on
     * restore the current state is re-fetched by the consumer via AiCoreClient, so a minimal
     * payload is sufficient to trigger reindex.
     */
    private IssueEventPayload issueRagPayload(IssueEntity issue, UUID actorId) {
        return new IssueEventPayload(
                issue.getId(),
                issue.getWorkspaceId(),
                issue.getProjectId(),
                actorId,
                issue.getTitle(),
                issue.getPriority(),
                issue.getStateId(),
                null,
                issue.getStateId(),
                Collections.emptyList(),
                Collections.emptyList()
        );
    }

    /**
     * Moves the issue to {@code stateId}; the target state must belong to the same project. When the
     * state actually changes, logs a {@code STATE_CHANGED} activity row and publishes
     * {@code issue.state.changed}, {@code notification.issue.state.changed} and
     * {@code rag.issue.index}.
     *
     * @return the updated issue detail
     */
    @Transactional
    public IssueDetailResponse updateIssueState(UUID issueId, UUID stateId) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = issueMapper.selectById(issueId);
        if (issue == null || Boolean.TRUE.equals(issue.getDeleted())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found");
        }
        permissionService.requireProjectRole(issue.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN, ProjectRole.DEVELOPER);

        if (stateId == null) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "State ID is required");
        }
        IssueStateEntity newState = issueStateMapper.selectById(stateId);
        if (newState == null || !newState.getProjectId().equals(issue.getProjectId())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "State not found in this project");
        }

        if (!stateId.equals(issue.getStateId())) {
            IssueStateEntity oldState = issueStateMapper.selectById(issue.getStateId());
            String oldStateName = oldState != null ? oldState.getName() : "UNKNOWN";

            logActivity(issueId, currentUser.getUserId(), "STATE_CHANGED", oldStateName, newState.getName(), null);

            UUID oldStateId = issue.getStateId();
            issue.setStateId(stateId);
            issueMapper.updateById(issue);

            // Fetch assignees and labels for payload
            List<UUID> assigneeIds = issueAssigneeMapper.selectList(
                    Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getIssueId, issueId)
            ).stream().map(IssueAssigneeEntity::getUserId).toList();

            List<UUID> labelIds = issueLabelRelationMapper.selectList(
                    Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getIssueId, issueId)
            ).stream().map(IssueLabelRelationEntity::getLabelId).toList();

            IssueEventPayload payload = new IssueEventPayload(
                    issue.getId(),
                    issue.getWorkspaceId(),
                    issue.getProjectId(),
                    currentUser.getUserId(),
                    issue.getTitle(),
                    issue.getPriority(),
                    issue.getStateId(),
                    oldStateId,
                    stateId,
                    assigneeIds,
                    labelIds
            );
            outboxEventPublisher.publishEvent("issue.state.changed", payload);
            outboxEventPublisher.publishEvent("notification.issue.state.changed", payload);
            outboxEventPublisher.publishEvent("rag.issue.index", payload);
        }

        return getIssueDetail(issueId);
    }

    /**
     * Replaces the issue's assignee set. Ids are deduplicated (the relation table enforces
     * {@code UNIQUE(issue_id, user_id)}) and each user must be a project member; newly assigned
     * users are auto-subscribed. When the set changed, logs an {@code ASSIGNEES_CHANGED} activity row
     * and publishes {@code issue.assigned}, {@code notification.issue.assigned} and
     * {@code rag.issue.index}.
     *
     * @return the updated issue detail
     */
    @Transactional
    public IssueDetailResponse updateIssueAssignees(UUID issueId, List<UUID> assigneeIds) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = issueMapper.selectById(issueId);
        if (issue == null || Boolean.TRUE.equals(issue.getDeleted())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found");
        }
        permissionService.requireProjectRole(issue.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN, ProjectRole.DEVELOPER);

        // Deduplicate to avoid unique-constraint violations on issue_assignees
        List<UUID> validAssigneeIds = distinctIds(assigneeIds);
        for (UUID userId : validAssigneeIds) {
            validateProjectMember(issue.getProjectId(), userId);
        }

        List<UUID> currentAssignees = issueAssigneeMapper.selectList(
                Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getIssueId, issueId)
        ).stream().map(IssueAssigneeEntity::getUserId).collect(Collectors.toList());

        boolean changed = !isListEquals(currentAssignees, validAssigneeIds);

        if (changed) {
            issueAssigneeMapper.delete(Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getIssueId, issueId));

            for (UUID userId : validAssigneeIds) {
                IssueAssigneeEntity assignee = new IssueAssigneeEntity();
                assignee.setId(UUID.randomUUID());
                assignee.setIssueId(issueId);
                assignee.setUserId(userId);
                issueAssigneeMapper.insert(assignee);
            }

            // Ensure (newly) assigned users are subscribed to the issue.
            subscriberService.subscribeMany(issueId, validAssigneeIds, SubscribeSource.ASSIGNEE);

            String oldAssigneesStr = currentAssignees.stream().map(this::getUserDisplayName).collect(Collectors.joining(", "));
            String newAssigneesStr = validAssigneeIds.stream().map(this::getUserDisplayName).collect(Collectors.joining(", "));
            logActivity(issueId, currentUser.getUserId(), "ASSIGNEES_CHANGED", oldAssigneesStr, newAssigneesStr, null);

            List<UUID> labelIds = issueLabelRelationMapper.selectList(
                    Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getIssueId, issueId)
            ).stream().map(IssueLabelRelationEntity::getLabelId).toList();

            IssueEventPayload payload = new IssueEventPayload(
                    issue.getId(),
                    issue.getWorkspaceId(),
                    issue.getProjectId(),
                    currentUser.getUserId(),
                    issue.getTitle(),
                    issue.getPriority(),
                    issue.getStateId(),
                    null,
                    issue.getStateId(),
                    validAssigneeIds,
                    labelIds
            );
            outboxEventPublisher.publishEvent("issue.assigned", payload);
            outboxEventPublisher.publishEvent("notification.issue.assigned", payload);
            outboxEventPublisher.publishEvent("rag.issue.index", payload);
        }

        return getIssueDetail(issueId);
    }

    /**
     * Replaces the issue's label set. Ids are deduplicated and each label must belong to the same
     * project. When the set changed, logs a {@code LABELS_CHANGED} activity row and publishes
     * {@code issue.updated} and {@code rag.issue.index}.
     *
     * @return the updated issue detail
     */
    @Transactional
    public IssueDetailResponse updateIssueLabels(UUID issueId, List<UUID> labelIds) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = issueMapper.selectById(issueId);
        if (issue == null || Boolean.TRUE.equals(issue.getDeleted())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found");
        }
        permissionService.requireProjectRole(issue.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN, ProjectRole.DEVELOPER);

        // Deduplicate to avoid unique-constraint violations on issue_label_relations
        List<UUID> validLabelIds = distinctIds(labelIds);
        for (UUID labelId : validLabelIds) {
            validateLabelInProject(issue.getProjectId(), labelId);
        }

        List<UUID> currentLabels = issueLabelRelationMapper.selectList(
                Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getIssueId, issueId)
        ).stream().map(IssueLabelRelationEntity::getLabelId).collect(Collectors.toList());

        boolean changed = !isListEquals(currentLabels, validLabelIds);

        if (changed) {
            issueLabelRelationMapper.delete(Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getIssueId, issueId));

            for (UUID labelId : validLabelIds) {
                IssueLabelRelationEntity relation = new IssueLabelRelationEntity();
                relation.setId(UUID.randomUUID());
                relation.setIssueId(issueId);
                relation.setLabelId(labelId);
                issueLabelRelationMapper.insert(relation);
            }

            String oldLabelsStr = currentLabels.stream().map(this::getLabelName).collect(Collectors.joining(", "));
            String newLabelsStr = validLabelIds.stream().map(this::getLabelName).collect(Collectors.joining(", "));
            logActivity(issueId, currentUser.getUserId(), "LABELS_CHANGED", oldLabelsStr, newLabelsStr, null);

            // Fetch current assignees for payload
            List<UUID> assigneeIds = issueAssigneeMapper.selectList(
                    Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getIssueId, issueId)
            ).stream().map(IssueAssigneeEntity::getUserId).toList();

            IssueEventPayload payload = new IssueEventPayload(
                    issue.getId(),
                    issue.getWorkspaceId(),
                    issue.getProjectId(),
                    currentUser.getUserId(),
                    issue.getTitle(),
                    issue.getPriority(),
                    issue.getStateId(),
                    null,
                    issue.getStateId(),
                    assigneeIds,
                    validLabelIds
            );
            outboxEventPublisher.publishEvent("issue.updated", payload);
            outboxEventPublisher.publishEvent("rag.issue.index", payload);
        }

        return getIssueDetail(issueId);
    }

    /**
     * Builds the full issue detail: key ({@code identifier-number}), state, assignees, labels,
     * activity history, and the live comment and attachment counts. Read-only; requires project
     * membership.
     *
     * @param issueId the issue to load
     * @return the assembled detail response
     */
    @Transactional(readOnly = true)
    public IssueDetailResponse getIssueDetail(UUID issueId) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = issueMapper.selectById(issueId);
        if (issue == null || Boolean.TRUE.equals(issue.getDeleted())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found");
        }
        permissionService.requireProjectMember(issue.getProjectId(), currentUser.getUserId());

        ProjectEntity project = projectMapper.selectById(issue.getProjectId());
        String issueKey = (project != null ? project.getIdentifier() : "UNKNOWN") + "-" + issue.getNumber();

        IssueStateEntity stateEntity = issueStateMapper.selectById(issue.getStateId());
        IssueStateResponse stateResp = stateEntity == null ? null : new IssueStateResponse(
                stateEntity.getId(), stateEntity.getProjectId(), stateEntity.getName(),
                stateEntity.getCategory(), stateEntity.getColor(), stateEntity.getSortOrder(), stateEntity.getIsDefault()
        );

        String creatorName = getUserDisplayName(issue.getCreatedBy());
        IssueDetailResponse.CreatedByVO createdBy = new IssueDetailResponse.CreatedByVO(issue.getCreatedBy(), creatorName);

        List<IssueAssigneeEntity> assignees = issueAssigneeMapper.selectList(
                Wrappers.<IssueAssigneeEntity>lambdaQuery().eq(IssueAssigneeEntity::getIssueId, issueId)
        );
        List<IssueDetailResponse.AssigneeVO> assigneeVOs = assignees.stream().map(a -> {
            String name = getUserDisplayName(a.getUserId());
            return new IssueDetailResponse.AssigneeVO(a.getUserId(), name, null);
        }).toList();

        List<IssueLabelRelationEntity> labelRelations = issueLabelRelationMapper.selectList(
                Wrappers.<IssueLabelRelationEntity>lambdaQuery().eq(IssueLabelRelationEntity::getIssueId, issueId)
        );
        List<IssueLabelResponse> labelResps = labelRelations.stream().map(r -> {
            IssueLabelEntity label = issueLabelMapper.selectById(r.getLabelId());
            return label == null ? null : new IssueLabelResponse(label.getId(), label.getProjectId(), label.getName(), label.getColor());
        }).filter(java.util.Objects::nonNull).toList();

        // Fetch activity history
        List<IssueActivityEntity> activities = issueActivityMapper.selectList(
                Wrappers.<IssueActivityEntity>lambdaQuery()
                        .eq(IssueActivityEntity::getIssueId, issueId)
                        .orderByDesc(IssueActivityEntity::getCreatedAt)
        );
        List<IssueActivityResponse> activityResps = activities.stream().map(act -> {
            String actorName = getUserDisplayName(act.getActorId());
            IssueActivityResponse.ActorVO actor = new IssueActivityResponse.ActorVO(act.getActorId(), actorName);
            return new IssueActivityResponse(
                    act.getId(), act.getIssueId(), actor, act.getActivityType(),
                    act.getOldValue(), act.getNewValue(), act.getMetadata(), act.getCreatedAt()
            );
        }).toList();

        long commentCount = issueCommentMapper.selectCount(
                Wrappers.<IssueCommentEntity>lambdaQuery().eq(IssueCommentEntity::getIssueId, issueId));

        return new IssueDetailResponse(
                issue.getId(), issue.getWorkspaceId(), issue.getProjectId(), issue.getNumber(), issueKey,
                issue.getTitle(), issue.getDescription(), stateResp, issue.getPriority(),
                createdBy, assigneeVOs, labelResps, issue.getStartDate(), issue.getDueDate(),
                (int) commentCount, issue.getAttachmentCount(), false, activityResps, issue.getCreatedAt(), issue.getUpdatedAt()
        );
    }

    // --- Issue States CRUD ---

    /**
     * Creates a state definition in the project (PROJECT_ADMIN). If the new state is marked default,
     * every other state in the project is first unset as default.
     *
     * @return the created state
     */
    @Transactional
    public IssueStateResponse createIssueState(UUID projectId, CreateIssueStateRequest request) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectRole(projectId, currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);

        IssueStateEntity state = new IssueStateEntity();
        state.setId(UUID.randomUUID());
        state.setProjectId(projectId);
        state.setName(requireText(request.name(), "State name"));
        state.setCategory(requireText(request.category(), "State category"));
        state.setColor(request.color());
        state.setSortOrder(request.sortOrder() != null ? request.sortOrder() : 1000);
        state.setIsDefault(request.isDefault() != null ? request.isDefault() : false);
        
        // If set to default, unset other defaults in this project
        if (Boolean.TRUE.equals(state.getIsDefault())) {
            issueStateMapper.update(null, Wrappers.<IssueStateEntity>lambdaUpdate()
                    .eq(IssueStateEntity::getProjectId, projectId)
                    .set(IssueStateEntity::getIsDefault, false));
        }

        issueStateMapper.insert(state);
        return toStateResponse(state);
    }

    /**
     * Updates the mutable fields of a state definition (PROJECT_ADMIN). Setting it default un-sets
     * the other states in the project, mirroring {@link #createIssueState}.
     *
     * @return the updated state
     */
    @Transactional
    public IssueStateResponse updateIssueStateDefinition(UUID stateId, UpdateIssueStateRequest request) {
        CurrentUser currentUser = getCurrentUser();
        IssueStateEntity state = issueStateMapper.selectById(stateId);
        if (state == null) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue state not found");
        }
        permissionService.requireProjectRole(state.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);

        if (request.name() != null) state.setName(requireText(request.name(), "State name"));
        if (request.category() != null) state.setCategory(requireText(request.category(), "State category"));
        if (request.color() != null) state.setColor(request.color());
        if (request.sortOrder() != null) state.setSortOrder(request.sortOrder());
        if (request.isDefault() != null) {
            state.setIsDefault(request.isDefault());
            if (Boolean.TRUE.equals(state.getIsDefault())) {
                issueStateMapper.update(null, Wrappers.<IssueStateEntity>lambdaUpdate()
                        .eq(IssueStateEntity::getProjectId, state.getProjectId())
                        .set(IssueStateEntity::getIsDefault, false));
            }
        }

        issueStateMapper.updateById(state);
        return toStateResponse(state);
    }

    /**
     * Soft-deletes a state definition (PROJECT_ADMIN). The default state and any state still used by
     * issues cannot be deleted. A repeat or concurrent delete is an idempotent no-op. Publishes
     * {@code issue_state.deleted} via the outbox.
     */
    @Transactional
    public void deleteIssueState(UUID stateId) {
        CurrentUser currentUser = getCurrentUser();
        // Lock the ACTIVE row; null = already deleted/missing -> idempotent no-op.
        IssueStateEntity state = issueStateMapper.selectActiveByIdForUpdate(stateId);
        if (state == null) {
            return;
        }
        permissionService.requireProjectRole(state.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);

        if (Boolean.TRUE.equals(state.getIsDefault())) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "Default state cannot be deleted");
        }

        Long issueCount = issueMapper.selectCount(
                Wrappers.<IssueEntity>lambdaQuery()
                        .eq(IssueEntity::getStateId, stateId)
                        .eq(IssueEntity::getDeleted, false)
        );
        if (issueCount > 0) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "State is currently used by issues and cannot be deleted");
        }

        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int updated = issueStateMapper.softDeleteById(stateId, currentUser.getUserId(), deletedAt, purgeAfter, updatedAt);
        if (updated == 0) {
            return; // lost a delete race
        }

        outboxEventPublisher.publishEvent("issue_state.deleted",
                stateLifecyclePayload(state, currentUser.getUserId(), "DELETED", deletedAt, purgeAfter));
    }

    /**
     * Restores a soft-deleted issue state within its 30-day window. The parent project must still be
     * active (else {@code PARENT_RESOURCE_DELETED}); permission is PROJECT_ADMIN. Default / in-use
     * guards are NOT re-applied on restore (they were enforced at delete time; a restored state that
     * is now in use simply appears as the issues' state again).
     */
    @Transactional
    public IssueStateResponse restoreIssueState(UUID stateId) {
        CurrentUser currentUser = getCurrentUser();
        IssueStateEntity state = issueStateMapper.selectDeletedByIdForUpdate(stateId);
        if (state == null) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue state not found in trash");
        }
        if (!retentionClock.isRestorable(state.getPurgeAfter())) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }
        if (projectMapper.selectById(state.getProjectId()) == null) {
            throw new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED, "Project is deleted; restore the project first");
        }
        permissionService.requireProjectRole(state.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = issueStateMapper.restoreById(stateId, now, updatedAt);
        if (restored == 0) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        outboxEventPublisher.publishEvent("issue_state.restored",
                stateLifecyclePayload(state, currentUser.getUserId(), "RESTORED", null, null));

        return toStateResponse(issueStateMapper.selectById(stateId));
    }

    /**
     * Lists the soft-deleted issue states of one project (the trash list), newest-deleted first.
     * Requires PROJECT_ADMIN; the project must be active.
     */
    @Transactional(readOnly = true)
    public PageResult<TrashItemResponse> listIssueStateTrash(UUID projectId, int page, int size) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectRole(projectId, currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);
        if (projectMapper.selectById(projectId) == null) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        Page<IssueStateEntity> pageParam = new Page<>(page, size);
        IPage<IssueStateEntity> trashPage = issueStateMapper.selectTrashPage(pageParam, projectId);

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(s -> {
            long remainingSeconds = s.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, s.getPurgeAfter()).toSeconds());
            boolean restorable = s.getPurgeAfter() != null && retentionClock.isRestorable(s.getPurgeAfter());
            return new TrashItemResponse(
                    "ISSUE_STATE",
                    s.getId(),
                    s.getName(),
                    null,
                    s.getProjectId(),
                    s.getProjectId(),
                    s.getDeletedBy(),
                    s.getDeletedAt(),
                    s.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    // --- Issue Labels CRUD ---

    /**
     * Lists the active labels of a project ordered by name. Requires project membership.
     *
     * @return the project's labels
     */
    @Transactional(readOnly = true)
    public List<IssueLabelResponse> listIssueLabels(UUID projectId) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectMember(projectId, currentUser.getUserId());

        List<IssueLabelEntity> list = issueLabelMapper.selectList(
                Wrappers.<IssueLabelEntity>lambdaQuery()
                        .eq(IssueLabelEntity::getProjectId, projectId)
                        .orderByAsc(IssueLabelEntity::getName)
        );
        return list.stream().map(this::toLabelResponse).toList();
    }

    /**
     * Creates a label in the project (PROJECT_ADMIN or DEVELOPER). The name must not already exist -
     * the duplicate check includes soft-deleted labels, because the {@code UNIQUE (project_id, name)}
     * index keeps a name reserved during the 30-day restore window; this surfaces a clean
     * {@code BAD_REQUEST} instead of a DB unique-constraint violation.
     *
     * @return the created label
     */
    @Transactional
    public IssueLabelResponse createIssueLabel(UUID projectId, CreateIssueLabelRequest request) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectRole(projectId, currentUser.getUserId(), ProjectRole.PROJECT_ADMIN, ProjectRole.DEVELOPER);

        // Check duplicates (including soft-deleted labels: the UNIQUE (project_id, name) index
        // reserves the name for the 30-day restore window, so a raw count surfaces a clean 409
        // instead of a DB unique-violation 500).
        long count = issueLabelMapper.countByNameAllStates(projectId, requireText(request.name(), "Label name"));
        if (count > 0) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "Label name already exists in this project");
        }

        IssueLabelEntity label = new IssueLabelEntity();
        label.setId(UUID.randomUUID());
        label.setProjectId(projectId);
        label.setName(requireText(request.name(), "Label name"));
        label.setColor(request.color());
        issueLabelMapper.insert(label);

        return toLabelResponse(label);
    }

    /**
     * Updates a label's name and/or color. Renames are duplicate-checked like
     * {@link #createIssueLabel} (including soft-deleted labels).
     *
     * @return the updated label
     */
    @Transactional
    public IssueLabelResponse updateIssueLabel(UUID labelId, UpdateIssueLabelRequest request) {
        CurrentUser currentUser = getCurrentUser();
        IssueLabelEntity label = issueLabelMapper.selectById(labelId);
        if (label == null) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Label not found");
        }
        permissionService.requireProjectRole(label.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN, ProjectRole.DEVELOPER);

        if (request.name() != null && !requireText(request.name(), "Label name").equals(label.getName())) {
            String labelName = requireText(request.name(), "Label name");
            // Check duplicates (including soft-deleted labels).
            long count = issueLabelMapper.countByNameAllStates(label.getProjectId(), labelName);
            if (count > 0) {
                throw new BizException(CoreErrorCode.BAD_REQUEST, "Label name already exists in this project");
            }
            label.setName(labelName);
        }

        if (request.color() != null) {
            label.setColor(request.color());
        }

        issueLabelMapper.updateById(label);
        return toLabelResponse(label);
    }

    /**
     * Soft-deletes a label (PROJECT_ADMIN). The {@code issue_label_relations} are kept so a restore
     * re-shows the label on its original issues; the name stays reserved by the
     * {@code UNIQUE (project_id, name)} index for the 30-day window. A repeat or concurrent delete
     * is an idempotent no-op. Publishes {@code issue_label.deleted} via the outbox.
     */
    @Transactional
    public void deleteIssueLabel(UUID labelId) {
        CurrentUser currentUser = getCurrentUser();
        // Lock the ACTIVE row; null = already deleted/missing -> idempotent no-op.
        IssueLabelEntity label = issueLabelMapper.selectActiveByIdForUpdate(labelId);
        if (label == null) {
            return;
        }
        permissionService.requireProjectRole(label.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);

        // Soft-delete the label only; KEEP issue_label_relations so restore re-shows the label on its
        // original issues (plan §5.6). The label is hidden on issues via the deleted_at IS NULL filter
        // (@TableLogic on IssueLabelEntity); relations are physically removed only when the label is
        // purged (later increment). The label name stays reserved by the UNIQUE (project_id, name)
        // index for the 30-day window.
        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int updated = issueLabelMapper.softDeleteById(labelId, currentUser.getUserId(), deletedAt, purgeAfter, updatedAt);
        if (updated == 0) {
            return; // lost a delete race
        }

        outboxEventPublisher.publishEvent("issue_label.deleted",
                labelLifecyclePayload(label, currentUser.getUserId(), "DELETED", deletedAt, purgeAfter));
    }

    /**
     * Restores a soft-deleted issue label within its 30-day window. The parent project must still be
     * active (else {@code PARENT_RESOURCE_DELETED}); permission is PROJECT_ADMIN (plan §2.6: State /
     * Label trash/restore is PROJECT_ADMIN-only - DEVELOPER may not delete or restore labels).
     * Restored relations re-show the label on its original issues automatically.
     */
    @Transactional
    public IssueLabelResponse restoreIssueLabel(UUID labelId) {
        CurrentUser currentUser = getCurrentUser();
        IssueLabelEntity label = issueLabelMapper.selectDeletedByIdForUpdate(labelId);
        if (label == null) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue label not found in trash");
        }
        if (!retentionClock.isRestorable(label.getPurgeAfter())) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }
        if (projectMapper.selectById(label.getProjectId()) == null) {
            throw new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED, "Project is deleted; restore the project first");
        }
        permissionService.requireProjectRole(label.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = issueLabelMapper.restoreById(labelId, now, updatedAt);
        if (restored == 0) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        outboxEventPublisher.publishEvent("issue_label.restored",
                labelLifecyclePayload(label, currentUser.getUserId(), "RESTORED", null, null));

        return toLabelResponse(issueLabelMapper.selectById(labelId));
    }

    /**
     * Lists the soft-deleted issue labels of one project (the trash list), newest-deleted first.
     * Requires PROJECT_ADMIN; the project must be active.
     */
    @Transactional(readOnly = true)
    public PageResult<TrashItemResponse> listIssueLabelTrash(UUID projectId, int page, int size) {
        CurrentUser currentUser = getCurrentUser();
        permissionService.requireProjectRole(projectId, currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);
        if (projectMapper.selectById(projectId) == null) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        Page<IssueLabelEntity> pageParam = new Page<>(page, size);
        IPage<IssueLabelEntity> trashPage = issueLabelMapper.selectTrashPage(pageParam, projectId);

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(l -> {
            long remainingSeconds = l.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, l.getPurgeAfter()).toSeconds());
            boolean restorable = l.getPurgeAfter() != null && retentionClock.isRestorable(l.getPurgeAfter());
            return new TrashItemResponse(
                    "ISSUE_LABEL",
                    l.getId(),
                    l.getName(),
                    null,
                    l.getProjectId(),
                    l.getProjectId(),
                    l.getDeletedBy(),
                    l.getDeletedAt(),
                    l.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    private ResourceLifecycleEventPayload stateLifecyclePayload(IssueStateEntity state, UUID actorId,
                                                                String operation, Instant deletedAt, Instant purgeAfter) {
        return new ResourceLifecycleEventPayload(
                "IssueState",
                state.getId(),
                null,
                state.getProjectId(),
                state.getProjectId(),
                actorId,
                operation,
                state.getLifecycleVersion() + 1,
                deletedAt,
                purgeAfter
        );
    }

    private ResourceLifecycleEventPayload labelLifecyclePayload(IssueLabelEntity label, UUID actorId,
                                                                String operation, Instant deletedAt, Instant purgeAfter) {
        return new ResourceLifecycleEventPayload(
                "IssueLabel",
                label.getId(),
                null,
                label.getProjectId(),
                label.getProjectId(),
                actorId,
                operation,
                label.getLifecycleVersion() + 1,
                deletedAt,
                purgeAfter
        );
    }

    private IssueStateResponse toStateResponse(IssueStateEntity s) {
        return new IssueStateResponse(
                s.getId(), s.getProjectId(), s.getName(), s.getCategory(), s.getColor(), s.getSortOrder(), s.getIsDefault()
        );
    }

    private IssueLabelResponse toLabelResponse(IssueLabelEntity l) {
        return new IssueLabelResponse(
                l.getId(), l.getProjectId(), l.getName(), l.getColor()
        );
    }

    private void validateProjectMember(UUID projectId, UUID userId) {
        ProjectMemberEntity member = projectMemberMapper.selectOne(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
                        .eq(ProjectMemberEntity::getUserId, userId)
        );
        if (member == null) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "User " + userId + " is not a member of this project");
        }
    }

    private void validateLabelInProject(UUID projectId, UUID labelId) {
        IssueLabelEntity label = issueLabelMapper.selectById(labelId);
        if (label == null || !label.getProjectId().equals(projectId)) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "Label " + labelId + " is not configured in this project");
        }
    }

    /**
     * Normalizes a list of relation ids by dropping nulls and duplicates.
     * Relation tables enforce UNIQUE(issue_id, member_id), so a duplicated id
     * in the request would otherwise surface as a 500 from a constraint violation.
     */
    private List<UUID> distinctIds(List<UUID> ids) {
        if (ids == null) {
            return Collections.emptyList();
        }
        return ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
    }

    private void validateDateRange(LocalDate startDate, LocalDate dueDate) {
        if (startDate != null && dueDate != null && dueDate.isBefore(startDate)) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "Due date cannot be earlier than start date");
        }
    }

    private String requireText(String value, String fieldName) {
        if (value == null || value.trim().isEmpty()) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, fieldName + " cannot be blank");
        }
        return value.trim();
    }

    private void logActivity(UUID issueId, UUID actorId, String activityType, String oldValue, String newValue, String metadata) {
        IssueActivityEntity activity = new IssueActivityEntity();
        activity.setId(UUID.randomUUID());
        activity.setIssueId(issueId);
        activity.setActorId(actorId);
        activity.setActivityType(activityType);
        activity.setOldValue(oldValue);
        activity.setNewValue(newValue);
        activity.setMetadata(metadata);
        issueActivityMapper.insert(activity);
    }

    private boolean isListEquals(List<UUID> list1, List<UUID> list2) {
        if (list1.size() != list2.size()) {
            return false;
        }
        List<UUID> temp1 = new ArrayList<>(list1);
        List<UUID> temp2 = new ArrayList<>(list2);
        Collections.sort(temp1);
        Collections.sort(temp2);
        return temp1.equals(temp2);
    }

    private String getUserDisplayName(UUID userId) {
        UserProfileEntity profile = userProfileMapper.selectById(userId);
        if (profile != null && profile.getDisplayName() != null) {
            return profile.getDisplayName();
        }
        return userId.toString();
    }

    private String getLabelName(UUID labelId) {
        IssueLabelEntity label = issueLabelMapper.selectById(labelId);
        return label != null ? label.getName() : labelId.toString();
    }

    private CurrentUser getCurrentUser() {
        CurrentUser currentUser = UserContextHolder.get();
        if (currentUser == null || currentUser.getUserId() == null) {
            throw new BizException(CoreErrorCode.UNAUTHORIZED);
        }
        return currentUser;
    }
}
