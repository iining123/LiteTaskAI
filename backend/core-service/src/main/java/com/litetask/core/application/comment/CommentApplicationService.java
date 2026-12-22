package com.litetask.core.application.comment;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.domain.comment.*;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.issue.IssueActivityEntity;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.dto.event.CommentEventPayload;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.AddReactionRequest;
import com.litetask.core.dto.request.CreateCommentRequest;
import com.litetask.core.dto.request.UpdateCommentRequest;
import com.litetask.core.dto.response.CommentResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.infrastructure.mapper.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Application service orchestrating the comment use-cases on issues: create/update/delete/restore,
 * trash listing, paginated listing and reactions, including {@code @mention} handling.
 *
 * <p>Each public method runs in its own transaction and requires project membership via
 * {@link PermissionService}. Mentions are merged from the request's explicit ids and text parsing
 * ({@link MentionParser}) and validated as project members - the author is always excluded so no
 * self-mention notifications are produced. Creating a comment auto-subscribes the commenter and every
 * valid mention to the issue (see {@link SubscriberService}). All mutations publish reliable domain
 * events through {@link OutboxEventPublisher} ({@code comment.*} lifecycle events plus
 * {@code rag.comment.*} for ai-service indexing); deletion is a soft delete with a retention-clocked
 * purge deadline (see {@link com.litetask.common.db.retention.RetentionClock}).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CommentApplicationService {

    private final IssueMapper issueMapper;
    private final IssueActivityMapper issueActivityMapper;
    private final IssueCommentMapper issueCommentMapper;
    private final CommentMentionMapper commentMentionMapper;
    private final CommentReactionMapper commentReactionMapper;
    private final UserProfileMapper userProfileMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final PermissionService permissionService;
    private final OutboxEventPublisher outboxEventPublisher;
    private final MentionParser mentionParser;
    private final SubscriberService subscriberService;
    private final RetentionClock retentionClock;
    private final ProjectMapper projectMapper;
    private final WorkspaceMapper workspaceMapper;

    /**
     * Creates a new comment on an active issue; the caller must be a member of the issue's project.
     * Mentioned users come from the request's {@code mentionedUserIds} merged with ids parsed from the
     * content text; both are validated as project members, and non-members are skipped with a warning.
     * The commenter and every valid mention are subscribed to the issue. Publishes
     * {@code comment.created} and {@code rag.comment.index}, plus {@code comment.mentioned} and
     * {@code notification.comment.mentioned} when there are mentions.
     *
     * @param issueId id of the issue to comment on
     * @param request content and mention ids
     * @return the created comment as a response DTO
     * @throws BizException if the caller is unauthenticated, not a project member, the issue is
     *                      missing/soft-deleted, or the content is blank
     */
    @Transactional
    public CommentResponse createComment(UUID issueId, CreateCommentRequest request) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = requireIssue(issueId);
        permissionService.requireProjectMember(issue.getProjectId(), currentUser.getUserId());

        String content = requireText(request.content(), "Content");

        IssueCommentEntity comment = new IssueCommentEntity();
        comment.setId(UUID.randomUUID());
        comment.setWorkspaceId(issue.getWorkspaceId());
        comment.setProjectId(issue.getProjectId());
        comment.setIssueId(issueId);
        comment.setContent(content);
        comment.setCreatedBy(currentUser.getUserId());
        comment.setDeleted(false);
        issueCommentMapper.insert(comment);

        // Mentions: frontend-supplied ids (validated as members) + text fallback parse.
        List<UUID> mentionIds = resolveValidMentions(
                issue.getProjectId(), currentUser.getUserId(), request.mentionedUserIds(), mentionParser.parseFromText(content)
        );
        for (UUID mentionedId : mentionIds) {
            CommentMentionEntity mention = new CommentMentionEntity();
            mention.setId(UUID.randomUUID());
            mention.setCommentId(comment.getId());
            mention.setIssueId(issueId);
            mention.setMentionedUserId(mentionedId);
            commentMentionMapper.insert(mention);
        }

        // Subscribe the commenter and every mentioned user to the issue.
        subscriberService.subscribe(issueId, currentUser.getUserId(), SubscribeSource.COMMENTER);
        if (!mentionIds.isEmpty()) {
            subscriberService.subscribeMany(issueId, mentionIds, SubscribeSource.MENTIONED);
        }

        logCommentActivity(issueId, currentUser.getUserId(), "COMMENTED", null, content, comment.getId());

        CommentEventPayload payload = new CommentEventPayload(
                comment.getId(), issueId, issue.getWorkspaceId(), issue.getProjectId(),
                currentUser.getUserId(), content, mentionIds
        );
        outboxEventPublisher.publishEvent("comment.created", payload);
        outboxEventPublisher.publishEvent("rag.comment.index", payload);
        if (!mentionIds.isEmpty()) {
            outboxEventPublisher.publishEvent("comment.mentioned", payload);
            outboxEventPublisher.publishEvent("notification.comment.mentioned", payload);
        }

        return toResponse(comment);
    }

    /**
     * Edits an existing comment's content; only the comment's author may edit it. Mentions are
     * recomputed from the edited text and the stored mention rows are replaced; subscription and
     * notification events are only emitted for users newly added by the edit (users already mentioned
     * are not re-notified). If the content is unchanged, nothing beyond the update itself happens.
     *
     * @param commentId id of the comment to edit
     * @param request the new content
     * @return the updated comment as a response DTO
     * @throws BizException if the caller is not the author or a project member, or the comment or its
     *                      parent issue is missing/soft-deleted
     */
    @Transactional
    public CommentResponse updateComment(UUID commentId, UpdateCommentRequest request) {
        CurrentUser currentUser = getCurrentUser();
        IssueCommentEntity comment = requireComment(commentId);

        // Only the author may edit their own comment.
        if (!currentUser.getUserId().equals(comment.getCreatedBy())) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Only the comment author can edit this comment");
        }
        permissionService.requireProjectMember(comment.getProjectId(), currentUser.getUserId());

        String oldContent = comment.getContent();
        String newContent = requireText(request.content(), "Content");

        comment.setContent(newContent);
        comment.setUpdatedBy(currentUser.getUserId());
        issueCommentMapper.updateById(comment);

        boolean contentChanged = !newContent.equals(oldContent);
        if (!contentChanged) {
            return toResponse(comment);
        }

        logCommentActivity(comment.getIssueId(), currentUser.getUserId(), "COMMENT_UPDATED", oldContent, newContent, commentId);

        // Recompute mentions from the edited text and replace the old records.
        Set<UUID> oldMentions = commentMentionMapper.selectList(
                Wrappers.<CommentMentionEntity>lambdaQuery().eq(CommentMentionEntity::getCommentId, commentId)
        ).stream().map(CommentMentionEntity::getMentionedUserId).collect(Collectors.toSet());

        List<UUID> newMentions = resolveValidMentions(
                comment.getProjectId(), currentUser.getUserId(), Collections.emptyList(), mentionParser.parseFromText(newContent)
        );

        commentMentionMapper.delete(Wrappers.<CommentMentionEntity>lambdaQuery().eq(CommentMentionEntity::getCommentId, commentId));
        for (UUID mentionedId : newMentions) {
            CommentMentionEntity mention = new CommentMentionEntity();
            mention.setId(UUID.randomUUID());
            mention.setCommentId(commentId);
            mention.setIssueId(comment.getIssueId());
            mention.setMentionedUserId(mentionedId);
            commentMentionMapper.insert(mention);
        }

        // Only notify/subscribe users who were not mentioned before the edit.
        List<UUID> addedMentions = newMentions.stream().filter(uid -> !oldMentions.contains(uid)).toList();
        subscriberService.subscribeMany(comment.getIssueId(), addedMentions, SubscribeSource.MENTIONED);

        CommentEventPayload payload = new CommentEventPayload(
                comment.getId(), comment.getIssueId(), comment.getWorkspaceId(), comment.getProjectId(),
                currentUser.getUserId(), newContent, newMentions
        );
        outboxEventPublisher.publishEvent("comment.updated", payload);
        outboxEventPublisher.publishEvent("rag.comment.index", payload);
        if (!addedMentions.isEmpty()) {
            CommentEventPayload mentionPayload = new CommentEventPayload(
                    comment.getId(), comment.getIssueId(), comment.getWorkspaceId(), comment.getProjectId(),
                    currentUser.getUserId(), newContent, addedMentions
            );
            outboxEventPublisher.publishEvent("comment.mentioned", mentionPayload);
            outboxEventPublisher.publishEvent("notification.comment.mentioned", mentionPayload);
        }

        return toResponse(comment);
    }

    /**
     * Soft-deletes a comment: marks it deleted with a {@code deletedAt}/{@code purgeAfter} computed from
     * {@link com.litetask.common.db.retention.RetentionClock} (30-day window), leaving it restorable.
     * Idempotent - if the active row is already gone (e.g. a lost delete race) it is a no-op with no
     * events. The parent issue must be active and the caller must be the comment author or a
     * {@code PROJECT_ADMIN}. Publishes {@code comment.deleted} and {@code rag.comment.delete}.
     */
    @Transactional
    public void deleteComment(UUID commentId) {
        CurrentUser currentUser = getCurrentUser();
        // Lock the ACTIVE row; null = already soft-deleted (or missing) -> idempotent no-op (no refresh
        // of deleted_at, no extension of purge_after, no events), matching plan §2.2.
        IssueCommentEntity comment = issueCommentMapper.selectActiveByIdForUpdate(commentId);
        if (comment == null) {
            return;
        }
        // Parent issue must be active: a comment under a soft-deleted issue is not reachable (#2).
        requireCommentIssueActive(comment);

        permissionService.requireProjectMember(comment.getProjectId(), currentUser.getUserId());

        // Author or project admin may delete.
        if (!currentUser.getUserId().equals(comment.getCreatedBy())) {
            permissionService.requireProjectRole(comment.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);
        }

        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int updated = issueCommentMapper.softDeleteById(commentId, currentUser.getUserId(), deletedAt, purgeAfter, updatedAt);
        if (updated == 0) {
            // Lost a delete race; nothing to publish.
            return;
        }

        logCommentActivity(comment.getIssueId(), currentUser.getUserId(), "COMMENT_DELETED", null, comment.getContent(), commentId);

        // comment.deleted is the unified lifecycle event (no business content, plan §7.1);
        // rag.comment.delete stays a CommentEventPayload so ai-service's existing RagIndexConsumer
        // deletes the comment vector.
        outboxEventPublisher.publishEvent("comment.deleted",
                commentLifecyclePayload(comment, currentUser.getUserId(), "DELETED", deletedAt, purgeAfter));
        outboxEventPublisher.publishEvent("rag.comment.delete", commentRagPayload(comment, currentUser.getUserId()));
    }

    /**
     * Restores a soft-deleted comment within its 30-day window (plan §2.3). The parent issue, project
     * and workspace must all still be active (else {@code PARENT_RESOURCE_DELETED}); permission is the
     * comment author or a PROJECT_ADMIN. The parent project is active, so the normal
     * {@code PermissionService} resolves the role (no {@code DeletedResourcePermissionService} needed,
     * unlike Workspace/Project restore).
     */
    @Transactional
    public CommentResponse restoreComment(UUID commentId) {
        CurrentUser currentUser = getCurrentUser();
        IssueCommentEntity comment = issueCommentMapper.selectDeletedByIdForUpdate(commentId);
        if (comment == null) {
            throw new BizException(CoreErrorCode.COMMENT_NOT_FOUND, "Comment not found in trash");
        }

        if (!retentionClock.isRestorable(comment.getPurgeAfter())) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        // Parent chain must be active (restore the parent first).
        if (issueMapper.selectById(comment.getIssueId()) == null
                || projectMapper.selectById(comment.getProjectId()) == null
                || workspaceMapper.selectById(comment.getWorkspaceId()) == null) {
            throw new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED, "Parent resource is deleted; restore it first");
        }

        if (!currentUser.getUserId().equals(comment.getCreatedBy())) {
            permissionService.requireProjectRole(comment.getProjectId(), currentUser.getUserId(), ProjectRole.PROJECT_ADMIN);
        }

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = issueCommentMapper.restoreById(commentId, now, updatedAt);
        if (restored == 0) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        outboxEventPublisher.publishEvent("comment.restored",
                commentLifecyclePayload(comment, currentUser.getUserId(), "RESTORED", null, null));
        outboxEventPublisher.publishEvent("rag.comment.index", commentRagPayload(comment, currentUser.getUserId()));

        return toResponse(issueCommentMapper.selectById(commentId));
    }

    /**
     * Lists the soft-deleted comments of one issue (the trash list), newest-deleted first. Plan §2.6:
     * a comment's author OR a PROJECT_ADMIN may view the trash. A PROJECT_ADMIN sees every deleted
     * comment on the issue; a regular member sees only their OWN (so a member does not see other
     * members' deleted comment content). The issue must be active (a deleted issue's comment trash is
     * not surfaced - restore the issue first).
     */
    @Transactional(readOnly = true)
    public PageResult<TrashItemResponse> listCommentTrash(UUID issueId, int page, int size) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = requireIssue(issueId);
        permissionService.requireProjectMember(issue.getProjectId(), currentUser.getUserId());

        // An admin sees all deleted comments; a regular member sees only the ones they authored.
        boolean isAdmin = permissionService.isProjectAdmin(issue.getProjectId(), currentUser.getUserId());
        UUID creatorFilter = isAdmin ? null : currentUser.getUserId();

        Page<IssueCommentEntity> pageParam = new Page<>(page, size);
        IPage<IssueCommentEntity> trashPage = issueCommentMapper.selectTrashPage(pageParam, issueId, creatorFilter);

        // restorable reflects the time window AND the full parent chain (issue / project / workspace)
        // still being active - an orphaned comment (parent deleted) shows as not restorable. The issue
        // is active (requireIssue above); project / workspace are checked here.
        boolean projectActive = projectMapper.selectById(issue.getProjectId()) != null;
        boolean workspaceActive = workspaceMapper.selectById(issue.getWorkspaceId()) != null;
        boolean parentActive = projectActive && workspaceActive;

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(c -> {
            long remainingSeconds = c.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, c.getPurgeAfter()).toSeconds());
            boolean restorable = c.getPurgeAfter() != null
                    && retentionClock.isRestorable(c.getPurgeAfter())
                    && parentActive;
            return new TrashItemResponse(
                    "COMMENT",
                    c.getId(),
                    c.getContent(),
                    c.getWorkspaceId(),
                    c.getProjectId(),
                    c.getIssueId(),
                    c.getDeletedBy(),
                    c.getDeletedAt(),
                    c.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    /**
     * Returns the active comments of an issue, oldest first, paged. Requires project membership.
     *
     * @return a page of comment response DTOs
     */
    @Transactional(readOnly = true)
    public PageResult<CommentResponse> listComments(UUID issueId, int page, int size) {
        CurrentUser currentUser = getCurrentUser();
        IssueEntity issue = requireIssue(issueId);
        permissionService.requireProjectMember(issue.getProjectId(), currentUser.getUserId());

        Page<IssueCommentEntity> pageParam = new Page<>(page, size);
        Page<IssueCommentEntity> result = issueCommentMapper.selectPage(
                pageParam,
                Wrappers.<IssueCommentEntity>lambdaQuery()
                        .eq(IssueCommentEntity::getIssueId, issueId)
                        .orderByAsc(IssueCommentEntity::getCreatedAt)
        );

        List<CommentResponse> items = result.getRecords().stream().map(this::toResponse).toList();
        return PageResult.of(items, page, size, result.getTotal());
    }

    /**
     * Adds an emoji reaction by the caller on a comment. Idempotent per (comment, user, emoji): if the
     * reaction already exists it is returned as-is without inserting a duplicate. Requires project
     * membership.
     *
     * @return the existing or newly added reaction
     */
    @Transactional
    public CommentResponse.ReactionVO addReaction(UUID commentId, AddReactionRequest request) {
        CurrentUser currentUser = getCurrentUser();
        IssueCommentEntity comment = requireComment(commentId);
        permissionService.requireProjectMember(comment.getProjectId(), currentUser.getUserId());
        String emoji = requireText(request.emoji(), "Emoji");

        CommentReactionEntity existing = commentReactionMapper.selectOne(
                Wrappers.<CommentReactionEntity>lambdaQuery()
                        .eq(CommentReactionEntity::getCommentId, commentId)
                        .eq(CommentReactionEntity::getUserId, currentUser.getUserId())
                        .eq(CommentReactionEntity::getEmoji, emoji)
        );
        if (existing != null) {
            return new CommentResponse.ReactionVO(
                    existing.getUserId(), getUserDisplayName(existing.getUserId()), existing.getEmoji(), existing.getCreatedAt()
            );
        }

        CommentReactionEntity reaction = new CommentReactionEntity();
        reaction.setId(UUID.randomUUID());
        reaction.setCommentId(commentId);
        reaction.setUserId(currentUser.getUserId());
        reaction.setEmoji(emoji);
        commentReactionMapper.insert(reaction);

        return new CommentResponse.ReactionVO(
                reaction.getUserId(), getUserDisplayName(reaction.getUserId()), reaction.getEmoji(), reaction.getCreatedAt()
        );
    }

    /**
     * Removes the caller's reaction with the given emoji from a comment. No-op when the reaction does
     * not exist. Requires project membership.
     */
    @Transactional
    public void removeReaction(UUID commentId, String emoji) {
        CurrentUser currentUser = getCurrentUser();
        IssueCommentEntity comment = requireComment(commentId);
        permissionService.requireProjectMember(comment.getProjectId(), currentUser.getUserId());

        commentReactionMapper.delete(
                Wrappers.<CommentReactionEntity>lambdaQuery()
                        .eq(CommentReactionEntity::getCommentId, commentId)
                        .eq(CommentReactionEntity::getUserId, currentUser.getUserId())
                        .eq(CommentReactionEntity::getEmoji, emoji)
        );
    }

    // --- helpers ---

    private IssueEntity requireIssue(UUID issueId) {
        IssueEntity issue = issueMapper.selectById(issueId);
        if (issue == null || Boolean.TRUE.equals(issue.getDeleted())) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "Issue not found");
        }
        return issue;
    }

    private IssueCommentEntity requireComment(UUID commentId) {
        IssueCommentEntity comment = issueCommentMapper.selectById(commentId);
        if (comment == null || Boolean.TRUE.equals(comment.getDeleted())) {
            throw new BizException(CoreErrorCode.COMMENT_NOT_FOUND);
        }
        // Parent issue must be active: a comment under a soft-deleted issue is not reachable by id -
        // update / delete / reaction on it would otherwise bypass the issue's deleted state (#2).
        requireCommentIssueActive(comment);
        return comment;
    }

    private void requireCommentIssueActive(IssueCommentEntity comment) {
        // selectById uses @TableLogic, so a soft-deleted issue resolves to null.
        if (issueMapper.selectById(comment.getIssueId()) == null) {
            throw new BizException(CoreErrorCode.COMMENT_NOT_FOUND);
        }
    }

    /**
     * Builds the unified lifecycle payload for a comment delete/restore. {@code lifecycleVersion} is
     * the post-operation value (the SQL bumps it by 1); {@code parentId} is the parent issue.
     */
    private ResourceLifecycleEventPayload commentLifecyclePayload(IssueCommentEntity comment, UUID actorId,
                                                                  String operation, Instant deletedAt, Instant purgeAfter) {
        return new ResourceLifecycleEventPayload(
                "Comment",
                comment.getId(),
                comment.getWorkspaceId(),
                comment.getProjectId(),
                comment.getIssueId(),
                actorId,
                operation,
                comment.getLifecycleVersion() + 1,
                deletedAt,
                purgeAfter
        );
    }

    /** Minimal CommentEventPayload for {@code rag.comment.delete} / {@code rag.comment.index}. */
    private CommentEventPayload commentRagPayload(IssueCommentEntity comment, UUID actorId) {
        return new CommentEventPayload(
                comment.getId(), comment.getIssueId(), comment.getWorkspaceId(), comment.getProjectId(),
                actorId, comment.getContent(), Collections.emptyList()
        );
    }

    /**
     * Merges explicit + text-parsed ids, drops nulls/dupes and the comment
     * author (no self-mention notifications), and keeps only project members.
     * Non-member ids are skipped with a warning rather than failing the comment.
     */
    private List<UUID> resolveValidMentions(UUID projectId, UUID authorId, List<UUID> explicit, List<UUID> parsed) {
        LinkedHashSet<UUID> merged = new LinkedHashSet<>();
        if (explicit != null) {
            explicit.stream().filter(Objects::nonNull).forEach(merged::add);
        }
        if (parsed != null) {
            parsed.stream().filter(Objects::nonNull).forEach(merged::add);
        }
        merged.remove(authorId);

        List<UUID> valid = new ArrayList<>();
        for (UUID userId : merged) {
            if (isProjectMember(projectId, userId)) {
                valid.add(userId);
            } else {
                log.warn("Skipping mention of non-project-member {} on project {}", userId, projectId);
            }
        }
        return valid;
    }

    private boolean isProjectMember(UUID projectId, UUID userId) {
        ProjectMemberEntity member = projectMemberMapper.selectOne(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
                        .eq(ProjectMemberEntity::getUserId, userId)
        );
        return member != null;
    }

    private CommentResponse toResponse(IssueCommentEntity comment) {
        CommentResponse.AuthorVO author = new CommentResponse.AuthorVO(
                comment.getCreatedBy(), getUserDisplayName(comment.getCreatedBy())
        );

        List<CommentResponse.MentionVO> mentions = commentMentionMapper.selectList(
                Wrappers.<CommentMentionEntity>lambdaQuery().eq(CommentMentionEntity::getCommentId, comment.getId())
        ).stream().map(m -> new CommentResponse.MentionVO(m.getMentionedUserId(), getUserDisplayName(m.getMentionedUserId()))).toList();

        List<CommentResponse.ReactionVO> reactions = commentReactionMapper.selectList(
                Wrappers.<CommentReactionEntity>lambdaQuery().eq(CommentReactionEntity::getCommentId, comment.getId())
        ).stream().map(r -> new CommentResponse.ReactionVO(r.getUserId(), getUserDisplayName(r.getUserId()), r.getEmoji(), r.getCreatedAt())).toList();

        return new CommentResponse(
                comment.getId(), comment.getIssueId(), author, comment.getContent(), mentions, reactions,
                comment.getCreatedAt(), comment.getUpdatedAt()
        );
    }

    private void logCommentActivity(UUID issueId, UUID actorId, String activityType, String oldValue, String newValue, UUID commentId) {
        IssueActivityEntity activity = new IssueActivityEntity();
        activity.setId(UUID.randomUUID());
        activity.setIssueId(issueId);
        activity.setActorId(actorId);
        activity.setActivityType(activityType);
        activity.setOldValue(oldValue);
        activity.setNewValue(newValue);
        activity.setMetadata(commentId != null ? commentId.toString() : null);
        issueActivityMapper.insert(activity);
    }

    private String getUserDisplayName(UUID userId) {
        UserProfileEntity profile = userProfileMapper.selectById(userId);
        if (profile != null && profile.getDisplayName() != null) {
            return profile.getDisplayName();
        }
        return userId.toString();
    }

    private String requireText(String value, String fieldName) {
        if (value == null || value.trim().isEmpty()) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, fieldName + " cannot be blank");
        }
        return value.trim();
    }

    private CurrentUser getCurrentUser() {
        CurrentUser currentUser = UserContextHolder.get();
        if (currentUser == null || currentUser.getUserId() == null) {
            throw new BizException(CoreErrorCode.UNAUTHORIZED);
        }
        return currentUser;
    }
}
