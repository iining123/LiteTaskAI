package com.litetask.core.application.comment;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.domain.comment.CommentMentionEntity;
import com.litetask.core.domain.comment.CommentReactionEntity;
import com.litetask.core.domain.comment.IssueCommentEntity;
import com.litetask.core.domain.comment.SubscribeSource;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.issue.IssueActivityEntity;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.AddReactionRequest;
import com.litetask.core.dto.request.CreateCommentRequest;
import com.litetask.core.dto.request.UpdateCommentRequest;
import com.litetask.core.dto.response.CommentResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.infrastructure.mapper.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CommentApplicationServiceTest {

    private IssueMapper issueMapper;
    private IssueActivityMapper issueActivityMapper;
    private IssueCommentMapper issueCommentMapper;
    private CommentMentionMapper commentMentionMapper;
    private CommentReactionMapper commentReactionMapper;
    private UserProfileMapper userProfileMapper;
    private ProjectMemberMapper projectMemberMapper;
    private PermissionService permissionService;
    private OutboxEventPublisher outboxEventPublisher;
    private SubscriberService subscriberService;
    private RetentionClock retentionClock;
    private ProjectMapper projectMapper;
    private WorkspaceMapper workspaceMapper;

    private CommentApplicationService service;

    // Real parser so service-level tests also exercise text fallback parsing.
    private final MentionParser mentionParser = new MentionParser();

    @BeforeEach
    void setUp() {
        issueMapper = mock(IssueMapper.class);
        issueActivityMapper = mock(IssueActivityMapper.class);
        issueCommentMapper = mock(IssueCommentMapper.class);
        commentMentionMapper = mock(CommentMentionMapper.class);
        commentReactionMapper = mock(CommentReactionMapper.class);
        userProfileMapper = mock(UserProfileMapper.class);
        projectMemberMapper = mock(ProjectMemberMapper.class);
        permissionService = mock(PermissionService.class);
        outboxEventPublisher = mock(OutboxEventPublisher.class);
        subscriberService = mock(SubscriberService.class);
        retentionClock = mock(RetentionClock.class);
        projectMapper = mock(ProjectMapper.class);
        workspaceMapper = mock(WorkspaceMapper.class);

        // requireIssue / requireComment's parent-issue-active check both call issueMapper.selectById;
        // a lenient active-issue default keeps the existing create/update/react tests passing without
        // each having to stub it. Specific stubs override per-issueId.
        lenient().when(issueMapper.selectById(any())).thenReturn(new IssueEntity());

        service = new CommentApplicationService(
                issueMapper, issueActivityMapper, issueCommentMapper, commentMentionMapper,
                commentReactionMapper, userProfileMapper, projectMemberMapper,
                permissionService, outboxEventPublisher, mentionParser, subscriberService,
                retentionClock, projectMapper, workspaceMapper
        );
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void createComment_withMentions_logsActivitySubscribesAndPublishesEvents() {
        UUID authorId = UUID.randomUUID();
        UUID mentionedId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        setCurrentUser(authorId);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(authorId));

        IssueEntity issue = newIssue(issueId, projectId, workspaceId);
        when(issueMapper.selectById(issueId)).thenReturn(issue);

        // Mentioned user is a valid project member.
        when(projectMemberMapper.selectOne(any())).thenReturn(new ProjectMemberEntity());

        // Response-building lookups.
        when(commentMentionMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(commentReactionMapper.selectList(any())).thenReturn(Collections.emptyList());

        CreateCommentRequest request = new CreateCommentRequest("Looks good!", List.of(mentionedId));

        CommentResponse response = service.createComment(issueId, request);

        assertNotNull(response);
        assertEquals("Looks good!", response.content());

        // Comment inserted.
        verify(issueCommentMapper).insert(any(IssueCommentEntity.class));

        // One mention record for the valid member.
        verify(commentMentionMapper, times(1)).insert(any(CommentMentionEntity.class));

        // Activity logged as COMMENTED.
        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("COMMENTED", activityCaptor.getValue().getActivityType());

        // Commenter + mentioned users subscribed.
        verify(subscriberService).subscribe(issueId, authorId, SubscribeSource.COMMENTER);
        verify(subscriberService).subscribeMany(eq(issueId), eq(List.of(mentionedId)), eq(SubscribeSource.MENTIONED));

        // Events: comment.created + rag.comment.index + comment.mentioned + notification.comment.mentioned.
        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(4)).publishEvent(eventTypeCaptor.capture(), any());
        List<String> eventTypes = eventTypeCaptor.getAllValues();
        assertTrue(eventTypes.contains("comment.created"));
        assertTrue(eventTypes.contains("rag.comment.index"));
        assertTrue(eventTypes.contains("comment.mentioned"));
        assertTrue(eventTypes.contains("notification.comment.mentioned"));
    }

    @Test
    void createComment_withoutMentions_publishesOnlyCreatedAndRagEvents() {
        UUID authorId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        setCurrentUser(authorId);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(authorId));

        when(issueMapper.selectById(issueId)).thenReturn(newIssue(issueId, projectId, workspaceId));
        when(commentMentionMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(commentReactionMapper.selectList(any())).thenReturn(Collections.emptyList());

        CreateCommentRequest request = new CreateCommentRequest("No mentions here", null);

        service.createComment(issueId, request);

        // No mention records, no mention events, no mention-based subscription.
        verify(commentMentionMapper, never()).insert(any(CommentMentionEntity.class));
        verify(subscriberService, never()).subscribeMany(any(), any(), any());
        verify(subscriberService).subscribe(issueId, authorId, SubscribeSource.COMMENTER);

        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(2)).publishEvent(eventTypeCaptor.capture(), any());
        List<String> eventTypes = eventTypeCaptor.getAllValues();
        assertTrue(eventTypes.contains("comment.created"));
        assertTrue(eventTypes.contains("rag.comment.index"));
    }

    @Test
    void createComment_nonMember_throwsBizException() {
        UUID authorId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(authorId);
        when(issueMapper.selectById(issueId)).thenReturn(newIssue(issueId, projectId, UUID.randomUUID()));
        doThrow(new BizException(CoreErrorCode.FORBIDDEN))
                .when(permissionService).requireProjectMember(eq(projectId), eq(authorId));

        CreateCommentRequest request = new CreateCommentRequest("hi", Collections.emptyList());

        BizException ex = assertThrows(BizException.class, () -> service.createComment(issueId, request));
        assertEquals(CoreErrorCode.FORBIDDEN.getCode(), ex.getErrorCode().getCode());
        verify(issueCommentMapper, never()).insert(any(IssueCommentEntity.class));
    }

    @Test
    void createComment_skipsNonMemberMentions() {
        UUID authorId = UUID.randomUUID();
        UUID nonMemberId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(authorId);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(authorId));
        when(issueMapper.selectById(issueId)).thenReturn(newIssue(issueId, projectId, UUID.randomUUID()));

        // Nobody is a project member -> all mentions filtered out.
        when(projectMemberMapper.selectOne(any())).thenReturn(null);
        when(commentMentionMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(commentReactionMapper.selectList(any())).thenReturn(Collections.emptyList());

        String content = "ping @[Bob](user:" + nonMemberId + ")";
        CreateCommentRequest request = new CreateCommentRequest(content, List.of(nonMemberId));

        service.createComment(issueId, request);

        // Comment still created, but no mention records / events / mention subscriptions.
        verify(issueCommentMapper).insert(any(IssueCommentEntity.class));
        verify(commentMentionMapper, never()).insert(any(CommentMentionEntity.class));
        verify(subscriberService, never()).subscribeMany(any(), any(), eq(SubscribeSource.MENTIONED));
        verify(outboxEventPublisher, never()).publishEvent(eq("comment.mentioned"), any());
        verify(outboxEventPublisher, never()).publishEvent(eq("notification.comment.mentioned"), any());

        // The text-parsed id was at least attempted for membership (parsed by real MentionParser).
        verify(projectMemberMapper, atLeastOnce()).selectOne(any());
    }

    @Test
    void createComment_excludesAuthorFromMentions() {
        UUID authorId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(authorId);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(authorId));
        when(issueMapper.selectById(issueId)).thenReturn(newIssue(issueId, projectId, UUID.randomUUID()));
        when(commentMentionMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(commentReactionMapper.selectList(any())).thenReturn(Collections.emptyList());

        // Author mentions themselves — should be dropped before any membership check.
        CreateCommentRequest request = new CreateCommentRequest("note to self", List.of(authorId));

        service.createComment(issueId, request);

        verify(commentMentionMapper, never()).insert(any(CommentMentionEntity.class));
        verify(projectMemberMapper, never()).selectOne(any());
        verify(outboxEventPublisher, never()).publishEvent(eq("comment.mentioned"), any());
    }

    @Test
    void updateComment_byNonAuthor_throwsForbidden() {
        UUID authorId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();

        setCurrentUser(otherUserId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        when(issueCommentMapper.selectById(commentId)).thenReturn(comment);

        UpdateCommentRequest request = new UpdateCommentRequest("edited");
        BizException ex = assertThrows(BizException.class, () -> service.updateComment(commentId, request));
        assertEquals(CoreErrorCode.FORBIDDEN.getCode(), ex.getErrorCode().getCode());
        // Must not reach permission/permission-role check or the DB write.
        verify(issueCommentMapper, never()).updateById(any(IssueCommentEntity.class));
    }

    @Test
    void updateComment_byAuthor_updatesContentAndReindexes() {
        UUID authorId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(authorId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        comment.setIssueId(issueId);
        comment.setProjectId(projectId);
        comment.setContent("old");
        when(issueCommentMapper.selectById(commentId)).thenReturn(comment);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(authorId));

        // No prior mentions; new content has none either.
        when(commentMentionMapper.selectList(any())).thenReturn(Collections.emptyList());

        UpdateCommentRequest request = new UpdateCommentRequest("new content");
        CommentResponse response = service.updateComment(commentId, request);

        assertEquals("new content", response.content());
        verify(issueCommentMapper).updateById(any(IssueCommentEntity.class));

        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(2)).publishEvent(eventTypeCaptor.capture(), any());
        List<String> eventTypes = eventTypeCaptor.getAllValues();
        assertTrue(eventTypes.contains("comment.updated"));
        assertTrue(eventTypes.contains("rag.comment.index"));

        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("COMMENT_UPDATED", activityCaptor.getValue().getActivityType());
    }

    @Test
    void deleteComment_byNonAuthorNonAdmin_throwsForbidden() {
        UUID authorId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(otherUserId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        comment.setProjectId(projectId);
        when(issueCommentMapper.selectActiveByIdForUpdate(commentId)).thenReturn(comment);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(otherUserId));
        doThrow(new BizException(CoreErrorCode.FORBIDDEN))
                .when(permissionService).requireProjectRole(eq(projectId), eq(otherUserId), eq(ProjectRole.PROJECT_ADMIN));

        assertThrows(BizException.class, () -> service.deleteComment(commentId));
        verify(issueCommentMapper, never()).softDeleteById(any(), any(), any(), any(), any());
    }

    @Test
    void deleteComment_byAuthor_softDeletesAndPublishesEvents() {
        UUID authorId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();

        setCurrentUser(authorId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        when(issueCommentMapper.selectActiveByIdForUpdate(commentId)).thenReturn(comment);
        doNothing().when(permissionService).requireProjectMember(any(), eq(authorId));

        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-15T10:00:00");
        when(retentionClock.now()).thenReturn(deletedAt);
        when(retentionClock.purgeAfter(deletedAt)).thenReturn(purgeAfter);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);
        when(issueCommentMapper.softDeleteById(eq(commentId), eq(authorId), eq(deletedAt), eq(purgeAfter), eq(updatedAt))).thenReturn(1);

        service.deleteComment(commentId);

        verify(issueCommentMapper).softDeleteById(eq(commentId), eq(authorId), eq(deletedAt), eq(purgeAfter), eq(updatedAt));

        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("COMMENT_DELETED", activityCaptor.getValue().getActivityType());

        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(2)).publishEvent(eventTypeCaptor.capture(), any());
        List<String> eventTypes = eventTypeCaptor.getAllValues();
        assertTrue(eventTypes.contains("comment.deleted"));
        assertTrue(eventTypes.contains("rag.comment.delete"));
    }

    @Test
    void deleteComment_alreadyDeleted_isIdempotentNoEventNoExtension() {
        UUID commentId = UUID.randomUUID();
        setCurrentUser(UUID.randomUUID());
        when(issueCommentMapper.selectActiveByIdForUpdate(commentId)).thenReturn(null);

        service.deleteComment(commentId);

        verify(issueCommentMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void deleteComment_parentIssueDeleted_throwsNotFound() {
        UUID authorId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();

        setCurrentUser(authorId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        comment.setIssueId(issueId);
        when(issueCommentMapper.selectActiveByIdForUpdate(commentId)).thenReturn(comment);
        when(issueMapper.selectById(issueId)).thenReturn(null); // parent issue soft-deleted

        BizException ex = assertThrows(BizException.class, () -> service.deleteComment(commentId));
        assertEquals(CoreErrorCode.COMMENT_NOT_FOUND, ex.getErrorCode());
        verify(issueCommentMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreComment_success_clearsLifecyclePublishesEvents() {
        UUID authorId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        setCurrentUser(authorId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        comment.setIssueId(issueId);
        comment.setProjectId(projectId);
        comment.setWorkspaceId(workspaceId);
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        comment.setPurgeAfter(purgeAfter);
        when(issueCommentMapper.selectDeletedByIdForUpdate(commentId)).thenReturn(comment);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        when(issueMapper.selectById(issueId)).thenReturn(new IssueEntity());
        when(projectMapper.selectById(projectId)).thenReturn(new ProjectEntity());
        when(workspaceMapper.selectById(workspaceId)).thenReturn(new WorkspaceEntity());

        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-20T10:00:00");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);
        when(issueCommentMapper.restoreById(eq(commentId), eq(now), eq(updatedAt))).thenReturn(1);
        when(issueCommentMapper.selectById(commentId)).thenReturn(comment);
        when(commentMentionMapper.selectList(any())).thenReturn(List.of());
        when(commentReactionMapper.selectList(any())).thenReturn(List.of());

        CommentResponse response = service.restoreComment(commentId);

        assertNotNull(response);
        verify(issueCommentMapper).restoreById(eq(commentId), eq(now), eq(updatedAt));
        verify(outboxEventPublisher).publishEvent(eq("comment.restored"), any(ResourceLifecycleEventPayload.class));
        verify(outboxEventPublisher).publishEvent(eq("rag.comment.index"), any());
    }

    @Test
    void restoreComment_notDeleted_throwsNotFound() {
        UUID commentId = UUID.randomUUID();
        setCurrentUser(UUID.randomUUID());
        when(issueCommentMapper.selectDeletedByIdForUpdate(commentId)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.restoreComment(commentId));
        assertEquals(CoreErrorCode.COMMENT_NOT_FOUND, ex.getErrorCode());
        verify(issueCommentMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreComment_expired_throwsRestoreExpired() {
        UUID authorId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        setCurrentUser(authorId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        Instant purgeAfter = Instant.parse("2026-01-10T10:00:00Z"); // past
        comment.setPurgeAfter(purgeAfter);
        when(issueCommentMapper.selectDeletedByIdForUpdate(commentId)).thenReturn(comment);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> service.restoreComment(commentId));
        assertEquals(CoreErrorCode.RESOURCE_RESTORE_EXPIRED, ex.getErrorCode());
        verify(issueCommentMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreComment_parentIssueDeleted_throwsParentDeleted() {
        UUID authorId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        setCurrentUser(authorId);
        IssueCommentEntity comment = newComment(commentId, authorId);
        comment.setIssueId(issueId);
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        comment.setPurgeAfter(purgeAfter);
        when(issueCommentMapper.selectDeletedByIdForUpdate(commentId)).thenReturn(comment);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        when(issueMapper.selectById(issueId)).thenReturn(null); // parent issue deleted

        BizException ex = assertThrows(BizException.class, () -> service.restoreComment(commentId));
        assertEquals(CoreErrorCode.PARENT_RESOURCE_DELETED, ex.getErrorCode());
        verify(issueCommentMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void listCommentTrash_returnsPaginatedTrash() {
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        setCurrentUser(UUID.randomUUID());
        IssueEntity issue = new IssueEntity();
        issue.setProjectId(projectId);
        issue.setWorkspaceId(workspaceId);
        when(issueMapper.selectById(issueId)).thenReturn(issue);
        // restorable reflects the parent chain (project + workspace active).
        when(projectMapper.selectById(projectId)).thenReturn(new ProjectEntity());
        when(workspaceMapper.selectById(workspaceId)).thenReturn(new WorkspaceEntity());

        UUID commentId = UUID.randomUUID();
        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        IssueCommentEntity c = newComment(commentId, UUID.randomUUID());
        c.setIssueId(issueId);
        c.setDeletedAt(deletedAt);
        c.setPurgeAfter(purgeAfter);

        @SuppressWarnings("unchecked")
        IPage<IssueCommentEntity> trashPage = mock(IPage.class);
        when(trashPage.getRecords()).thenReturn(List.of(c));
        when(trashPage.getTotal()).thenReturn(1L);
        when(issueCommentMapper.selectTrashPage(any(Page.class), eq(issueId), any())).thenReturn(trashPage);

        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);

        PageResult<TrashItemResponse> result = service.listCommentTrash(issueId, 1, 20);

        assertEquals(1L, result.getTotal());
        TrashItemResponse item = result.getItems().get(0);
        assertEquals("COMMENT", item.resourceType());
        assertEquals(commentId, item.resourceId());
        assertEquals(issueId, item.parentId());
        assertTrue(item.restorable());
    }

    @Test
    void addReaction_insertsWhenAbsent() {
        UUID userId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(userId);
        IssueCommentEntity comment = newComment(commentId, userId);
        comment.setProjectId(projectId);
        when(issueCommentMapper.selectById(commentId)).thenReturn(comment);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));
        when(commentReactionMapper.selectOne(any())).thenReturn(null);

        CommentResponse.ReactionVO vo = service.addReaction(commentId, new AddReactionRequest("+1"));

        assertEquals("+1", vo.emoji());
        verify(commentReactionMapper).insert(any(CommentReactionEntity.class));
    }

    @Test
    void addReaction_isIdempotentWhenAlreadyPresent() {
        UUID userId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(userId);
        IssueCommentEntity comment = newComment(commentId, userId);
        comment.setProjectId(projectId);
        when(issueCommentMapper.selectById(commentId)).thenReturn(comment);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));

        CommentReactionEntity existing = new CommentReactionEntity();
        existing.setCommentId(commentId);
        existing.setUserId(userId);
        existing.setEmoji("+1");
        when(commentReactionMapper.selectOne(any())).thenReturn(existing);

        service.addReaction(commentId, new AddReactionRequest("+1"));

        verify(commentReactionMapper, never()).insert(any(CommentReactionEntity.class));
    }

    @Test
    void removeReaction_deletesOwnReaction() {
        UUID userId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        setCurrentUser(userId);
        IssueCommentEntity comment = newComment(commentId, userId);
        comment.setProjectId(projectId);
        when(issueCommentMapper.selectById(commentId)).thenReturn(comment);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));

        service.removeReaction(commentId, "+1");

        verify(commentReactionMapper).delete(any());
    }

    // --- fixtures ---

    private void setCurrentUser(UUID userId) {
        UserContextHolder.set(new CurrentUser(userId, "user@example.com", "Tester"));
    }

    private IssueEntity newIssue(UUID issueId, UUID projectId, UUID workspaceId) {
        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setProjectId(projectId);
        issue.setWorkspaceId(workspaceId);
        issue.setDeleted(false);
        return issue;
    }

    private IssueCommentEntity newComment(UUID commentId, UUID authorId) {
        IssueCommentEntity comment = new IssueCommentEntity();
        comment.setId(commentId);
        comment.setCreatedBy(authorId);
        comment.setContent("content");
        comment.setDeleted(false);
        comment.setWorkspaceId(UUID.randomUUID());
        comment.setProjectId(UUID.randomUUID());
        comment.setIssueId(UUID.randomUUID());
        return comment;
    }
}
