package com.litetask.core.application.issue;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.outbox.OutboxPublisherJob;
import com.litetask.core.application.comment.SubscriberService;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.issue.*;
import com.litetask.core.domain.outbox.LocalOutboxEventEntity;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.dto.event.IssueEventPayload;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.CreateIssueRequest;
import com.litetask.core.dto.response.IssueDetailResponse;
import com.litetask.core.infrastructure.mapper.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class IssueApplicationServiceTest {

    private ProjectMapper projectMapper;
    private IssueMapper issueMapper;
    private IssueStateMapper issueStateMapper;
    private IssueLabelMapper issueLabelMapper;
    private IssueAssigneeMapper issueAssigneeMapper;
    private IssueLabelRelationMapper issueLabelRelationMapper;
    private IssueActivityMapper issueActivityMapper;
    private UserProfileMapper userProfileMapper;
    private ProjectMemberMapper projectMemberMapper;
    private PermissionService permissionService;
    private OutboxEventPublisher outboxEventPublisher;
    private SubscriberService subscriberService;
    private IssueCommentMapper issueCommentMapper;
    private WorkspaceMapper workspaceMapper;
    private RetentionClock retentionClock;
    private LocalOutboxEventMapper outboxEventMapper;
    private RabbitTemplate rabbitTemplate;

    private IssueApplicationService service;

    @BeforeEach
    void setUp() {
        projectMapper = mock(ProjectMapper.class);
        issueMapper = mock(IssueMapper.class);
        issueStateMapper = mock(IssueStateMapper.class);
        issueLabelMapper = mock(IssueLabelMapper.class);
        issueAssigneeMapper = mock(IssueAssigneeMapper.class);
        issueLabelRelationMapper = mock(IssueLabelRelationMapper.class);
        issueActivityMapper = mock(IssueActivityMapper.class);
        userProfileMapper = mock(UserProfileMapper.class);
        projectMemberMapper = mock(ProjectMemberMapper.class);
        permissionService = mock(PermissionService.class);
        outboxEventPublisher = mock(OutboxEventPublisher.class);
        subscriberService = mock(SubscriberService.class);
        issueCommentMapper = mock(IssueCommentMapper.class);
        workspaceMapper = mock(WorkspaceMapper.class);
        retentionClock = mock(RetentionClock.class);
        outboxEventMapper = mock(LocalOutboxEventMapper.class);
        rabbitTemplate = mock(RabbitTemplate.class);

        // selectCount returns Long; default to 0 so getIssueDetail callers don't NPE on unboxing.
        lenient().when(issueCommentMapper.selectCount(any())).thenReturn(0L);

        service = new IssueApplicationService(
                projectMapper, issueMapper, issueStateMapper, issueLabelMapper,
                issueAssigneeMapper, issueLabelRelationMapper, issueActivityMapper,
                userProfileMapper, projectMemberMapper, permissionService, outboxEventPublisher,
                subscriberService, issueCommentMapper, workspaceMapper, retentionClock
        );
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void createIssue_success_generatesIncrementedNumberAndLogsActivityAndOutbox() {
        UUID userId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        // Mock permission check (does nothing -> permission valid)
        doNothing().when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN), eq(ProjectRole.DEVELOPER));

        // Mock project mapper
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        project.setIdentifier("PROJ");
        project.setIssueNumberCounter(10);
        project.setDeleted(false);
        when(projectMapper.selectByIdForUpdate(projectId)).thenReturn(project);
        when(projectMapper.selectById(projectId)).thenReturn(project);

        // Mock default state
        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setProjectId(projectId);
        state.setName("TODO");
        state.setIsDefault(true);
        when(issueStateMapper.selectById(stateId)).thenReturn(state);

        // Mock issue select for detail response
        IssueEntity issue = new IssueEntity();
        issue.setId(UUID.randomUUID());
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setNumber(11);
        issue.setTitle("New Issue");
        issue.setStateId(stateId);
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        when(issueMapper.selectById(any())).thenReturn(issue);

        // Mock User Profile
        UserProfileEntity profile = new UserProfileEntity();
        profile.setUserId(userId);
        profile.setDisplayName("Tester");
        when(userProfileMapper.selectById(userId)).thenReturn(profile);

        // Mock empty assignees and labels for detail response
        when(issueAssigneeMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueLabelRelationMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueActivityMapper.selectList(any())).thenReturn(Collections.emptyList());

        CreateIssueRequest request = new CreateIssueRequest(
                "New Issue", "Desc", stateId, "HIGH",
                Collections.emptyList(), Collections.emptyList(), null, null
        );

        IssueDetailResponse response = service.createIssue(projectId, request);

        // Verify project counter updated
        assertEquals(11, project.getIssueNumberCounter());
        verify(projectMapper).updateById(project);

        // Verify issue inserted
        verify(issueMapper).insert(any(IssueEntity.class));

        // Verify activity logged
        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("CREATED", activityCaptor.getValue().getActivityType());
        assertEquals("New Issue", activityCaptor.getValue().getNewValue());

        // Verify outbox published (issue.created + rag.issue.index = 2)
        verify(outboxEventPublisher, times(2)).publishEvent(anyString(), any());

        // Verify response
        assertNotNull(response);
        assertEquals(11, response.number());
        assertEquals("PROJ-11", response.issueKey());
    }

    @Test
    void createIssue_permissionDenied_throwsBizException() {
        UUID userId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        doThrow(new BizException(CoreErrorCode.FORBIDDEN))
                .when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN), eq(ProjectRole.DEVELOPER));

        CreateIssueRequest request = new CreateIssueRequest(
                "New Issue", "Desc", null, "HIGH",
                Collections.emptyList(), Collections.emptyList(), null, null
        );

        assertThrows(BizException.class, () -> service.createIssue(projectId, request));
    }

    @Test
    void createIssue_deduplicatesAssigneeAndLabelIds() {
        UUID userId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();
        UUID assignee1 = UUID.randomUUID();
        UUID assignee2 = UUID.randomUUID();
        UUID label1 = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        doNothing().when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN), eq(ProjectRole.DEVELOPER));

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        project.setIdentifier("PROJ");
        project.setIssueNumberCounter(0);
        project.setDeleted(false);
        when(projectMapper.selectByIdForUpdate(projectId)).thenReturn(project);
        when(projectMapper.selectById(projectId)).thenReturn(project);

        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setProjectId(projectId);
        state.setName("TODO");
        when(issueStateMapper.selectById(stateId)).thenReturn(state);

        IssueEntity issue = new IssueEntity();
        issue.setId(UUID.randomUUID());
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setNumber(1);
        issue.setTitle("Dup Issue");
        issue.setStateId(stateId);
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        when(issueMapper.selectById(any())).thenReturn(issue);

        UserProfileEntity profile = new UserProfileEntity();
        profile.setUserId(userId);
        profile.setDisplayName("Tester");
        when(userProfileMapper.selectById(userId)).thenReturn(profile);

        // Assignees are valid project members
        ProjectMemberEntity member = new ProjectMemberEntity();
        member.setProjectId(projectId);
        member.setUserId(assignee1);
        member.setRole(ProjectRole.DEVELOPER);
        when(projectMemberMapper.selectOne(any())).thenReturn(member);

        // Label belongs to the project
        IssueLabelEntity label = new IssueLabelEntity();
        label.setId(label1);
        label.setProjectId(projectId);
        label.setName("Bug");
        when(issueLabelMapper.selectById(label1)).thenReturn(label);

        // Empty relation/activity lists for the detail response
        when(issueAssigneeMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueLabelRelationMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueActivityMapper.selectList(any())).thenReturn(Collections.emptyList());

        // Duplicated assignee1 and label1 in the request
        CreateIssueRequest request = new CreateIssueRequest(
                "Dup Issue", "Desc", stateId, "MEDIUM",
                List.of(assignee1, assignee1, assignee2), List.of(label1, label1), null, null
        );

        service.createIssue(projectId, request);

        // Distinct assignees (assignee1, assignee2) -> exactly 2 inserts, not 3
        verify(issueAssigneeMapper, times(2)).insert(any(IssueAssigneeEntity.class));
        // Distinct label (label1) -> exactly 1 insert, not 2
        verify(issueLabelRelationMapper, times(1)).insert(any(IssueLabelRelationEntity.class));
    }

    @Test
    void updateIssueLabels_publishesOutboxEvents() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();
        UUID labelId1 = UUID.randomUUID();
        UUID labelId2 = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        // Mock issue
        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setTitle("Test Issue");
        issue.setNumber(1);
        issue.setStateId(stateId);
        issue.setPriority("MEDIUM");
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        when(issueMapper.selectById(issueId)).thenReturn(issue);

        // Mock permission
        doNothing().when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN), eq(ProjectRole.DEVELOPER));
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));

        // Mock labels exist in project
        IssueLabelEntity label1 = new IssueLabelEntity();
        label1.setId(labelId1);
        label1.setProjectId(projectId);
        label1.setName("Bug");
        when(issueLabelMapper.selectById(labelId1)).thenReturn(label1);

        IssueLabelEntity label2 = new IssueLabelEntity();
        label2.setId(labelId2);
        label2.setProjectId(projectId);
        label2.setName("Feature");
        when(issueLabelMapper.selectById(labelId2)).thenReturn(label2);

        // Mock current labels (empty, so change is detected)
        when(issueLabelRelationMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueAssigneeMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueActivityMapper.selectList(any())).thenReturn(Collections.emptyList());

        // Mock project for detail
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setIdentifier("PROJ");
        project.setWorkspaceId(workspaceId);
        when(projectMapper.selectById(projectId)).thenReturn(project);

        // Mock state for detail
        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setProjectId(projectId);
        state.setName("TODO");
        when(issueStateMapper.selectById(stateId)).thenReturn(state);

        // Mock user profile
        UserProfileEntity profile = new UserProfileEntity();
        profile.setUserId(userId);
        profile.setDisplayName("Tester");
        when(userProfileMapper.selectById(userId)).thenReturn(profile);

        List<UUID> newLabels = List.of(labelId1, labelId2);
        service.updateIssueLabels(issueId, newLabels);

        // Verify outbox published: issue.updated + rag.issue.index
        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(2)).publishEvent(eventTypeCaptor.capture(), any());

        List<String> publishedEventTypes = eventTypeCaptor.getAllValues();
        assertTrue(publishedEventTypes.contains("issue.updated"), "Should publish issue.updated");
        assertTrue(publishedEventTypes.contains("rag.issue.index"), "Should publish rag.issue.index");

        // Verify activity logged
        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("LABELS_CHANGED", activityCaptor.getValue().getActivityType());
    }

    @Test
    void updateIssueState_logsActivityAndPublishesOutboxEvents() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID oldStateId = UUID.randomUUID();
        UUID newStateId = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setTitle("Test Issue");
        issue.setNumber(1);
        issue.setStateId(oldStateId);
        issue.setPriority("MEDIUM");
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        when(issueMapper.selectById(issueId)).thenReturn(issue);

        doNothing().when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN), eq(ProjectRole.DEVELOPER));
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));

        IssueStateEntity oldState = new IssueStateEntity();
        oldState.setId(oldStateId);
        oldState.setProjectId(projectId);
        oldState.setName("TODO");
        oldState.setCategory("BACKLOG");
        when(issueStateMapper.selectById(oldStateId)).thenReturn(oldState);

        IssueStateEntity newState = new IssueStateEntity();
        newState.setId(newStateId);
        newState.setProjectId(projectId);
        newState.setName("IN_PROGRESS");
        newState.setCategory("STARTED");
        when(issueStateMapper.selectById(newStateId)).thenReturn(newState);

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setIdentifier("PROJ");
        project.setWorkspaceId(workspaceId);
        when(projectMapper.selectById(projectId)).thenReturn(project);

        UserProfileEntity profile = new UserProfileEntity();
        profile.setUserId(userId);
        profile.setDisplayName("Tester");
        when(userProfileMapper.selectById(userId)).thenReturn(profile);

        when(issueAssigneeMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueLabelRelationMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueActivityMapper.selectList(any())).thenReturn(Collections.emptyList());

        service.updateIssueState(issueId, newStateId);

        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("STATE_CHANGED", activityCaptor.getValue().getActivityType());
        assertEquals("TODO", activityCaptor.getValue().getOldValue());
        assertEquals("IN_PROGRESS", activityCaptor.getValue().getNewValue());

        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(3)).publishEvent(eventTypeCaptor.capture(), any());
        List<String> publishedEventTypes = eventTypeCaptor.getAllValues();
        assertTrue(publishedEventTypes.contains("issue.state.changed"));
        assertTrue(publishedEventTypes.contains("notification.issue.state.changed"));
        assertTrue(publishedEventTypes.contains("rag.issue.index"));
    }

    @Test
    void updateIssueAssignees_logsActivityAndPublishesNotificationEvent() {
        UUID userId = UUID.randomUUID();
        UUID assigneeId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setTitle("Test Issue");
        issue.setNumber(1);
        issue.setStateId(stateId);
        issue.setPriority("MEDIUM");
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        when(issueMapper.selectById(issueId)).thenReturn(issue);

        doNothing().when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN), eq(ProjectRole.DEVELOPER));
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));

        ProjectMemberEntity assigneeMember = new ProjectMemberEntity();
        assigneeMember.setProjectId(projectId);
        assigneeMember.setUserId(assigneeId);
        assigneeMember.setRole(ProjectRole.DEVELOPER);
        when(projectMemberMapper.selectOne(any())).thenReturn(assigneeMember);

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setIdentifier("PROJ");
        project.setWorkspaceId(workspaceId);
        when(projectMapper.selectById(projectId)).thenReturn(project);

        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setProjectId(projectId);
        state.setName("TODO");
        state.setCategory("BACKLOG");
        when(issueStateMapper.selectById(stateId)).thenReturn(state);

        UserProfileEntity actorProfile = new UserProfileEntity();
        actorProfile.setUserId(userId);
        actorProfile.setDisplayName("Tester");
        when(userProfileMapper.selectById(userId)).thenReturn(actorProfile);

        UserProfileEntity assigneeProfile = new UserProfileEntity();
        assigneeProfile.setUserId(assigneeId);
        assigneeProfile.setDisplayName("Assignee");
        when(userProfileMapper.selectById(assigneeId)).thenReturn(assigneeProfile);

        when(issueAssigneeMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueLabelRelationMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueActivityMapper.selectList(any())).thenReturn(Collections.emptyList());

        service.updateIssueAssignees(issueId, List.of(assigneeId));

        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("ASSIGNEES_CHANGED", activityCaptor.getValue().getActivityType());
        assertEquals("Assignee", activityCaptor.getValue().getNewValue());

        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(3)).publishEvent(eventTypeCaptor.capture(), any());
        List<String> publishedEventTypes = eventTypeCaptor.getAllValues();
        assertTrue(publishedEventTypes.contains("issue.assigned"));
        assertTrue(publishedEventTypes.contains("notification.issue.assigned"));
        assertTrue(publishedEventTypes.contains("rag.issue.index"));
    }

    @Test
    void getIssueDetail_includesActivities() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setTitle("Test Issue");
        issue.setNumber(1);
        issue.setStateId(stateId);
        issue.setPriority("MEDIUM");
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        when(issueMapper.selectById(issueId)).thenReturn(issue);

        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setIdentifier("PROJ");
        project.setWorkspaceId(workspaceId);
        when(projectMapper.selectById(projectId)).thenReturn(project);

        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setProjectId(projectId);
        state.setName("TODO");
        state.setCategory("TODO");
        when(issueStateMapper.selectById(stateId)).thenReturn(state);

        UserProfileEntity profile = new UserProfileEntity();
        profile.setUserId(userId);
        profile.setDisplayName("Tester");
        when(userProfileMapper.selectById(userId)).thenReturn(profile);

        when(issueAssigneeMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueLabelRelationMapper.selectList(any())).thenReturn(Collections.emptyList());

        // Mock activities
        IssueActivityEntity activity1 = new IssueActivityEntity();
        activity1.setId(UUID.randomUUID());
        activity1.setIssueId(issueId);
        activity1.setActorId(userId);
        activity1.setActivityType("CREATED");
        activity1.setNewValue("Test Issue");
        activity1.setCreatedAt(LocalDateTime.now());

        IssueActivityEntity activity2 = new IssueActivityEntity();
        activity2.setId(UUID.randomUUID());
        activity2.setIssueId(issueId);
        activity2.setActorId(userId);
        activity2.setActivityType("STATE_CHANGED");
        activity2.setOldValue("TODO");
        activity2.setNewValue("IN_PROGRESS");
        activity2.setCreatedAt(LocalDateTime.now());

        when(issueActivityMapper.selectList(any())).thenReturn(List.of(activity2, activity1));
        when(issueCommentMapper.selectCount(any())).thenReturn(5L);

        IssueDetailResponse response = service.getIssueDetail(issueId);

        assertNotNull(response);
        assertNotNull(response.activities());
        assertEquals(2, response.activities().size());
        assertEquals("STATE_CHANGED", response.activities().get(0).activityType());
        assertEquals("CREATED", response.activities().get(1).activityType());
        assertEquals(5, response.commentCount());
        // attachmentCount is read from the issue row (denormalized counter maintained by the MQ
        // consumer); the test entity never sets it, so the primitive default 0 is returned.
        assertEquals(0, response.attachmentCount());
    }

    // ---------------------------------------------------------------------------------
    // Recoverable soft-delete / restore (task card B)
    // ---------------------------------------------------------------------------------

    @Test
    void deleteIssue_writesLifecycleFieldsAndPublishesLifecycleAndRagEvents() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setTitle("To be deleted");
        issue.setNumber(1);
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        issue.setLifecycleVersion(0L);
        when(issueMapper.selectActiveByIdForUpdate(issueId)).thenReturn(issue);

        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = deletedAt.plus(Duration.ofDays(30));
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-15T10:00:00");
        when(retentionClock.now()).thenReturn(deletedAt);
        when(retentionClock.purgeAfter(deletedAt)).thenReturn(purgeAfter);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);
        when(issueMapper.softDeleteById(eq(issueId), eq(userId), eq(deletedAt), eq(purgeAfter), eq(updatedAt))).thenReturn(1);

        service.deleteIssue(issueId);

        // Explicit conditional update, NOT BaseMapper.deleteById.
        verify(issueMapper, never()).deleteById(any(java.io.Serializable.class));
        verify(issueMapper).softDeleteById(eq(issueId), eq(userId), eq(deletedAt), eq(purgeAfter), eq(updatedAt));

        // DELETED activity written.
        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("DELETED", activityCaptor.getValue().getActivityType());

        // Lifecycle event (ResourceLifecycleEventPayload) + RAG event (IssueEventPayload).
        ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<String> typeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(2)).publishEvent(typeCaptor.capture(), payloadCaptor.capture());
        List<String> types = typeCaptor.getAllValues();
        assertTrue(types.contains("issue.deleted"));
        assertTrue(types.contains("rag.issue.delete"));

        ResourceLifecycleEventPayload lifecycle = (ResourceLifecycleEventPayload) payloadCaptor.getAllValues().get(types.indexOf("issue.deleted"));
        assertEquals("Issue", lifecycle.resourceType());
        assertEquals(issueId, lifecycle.resourceId());
        assertEquals(workspaceId, lifecycle.workspaceId());
        assertEquals(projectId, lifecycle.projectId());
        assertEquals(userId, lifecycle.actorId());
        assertEquals("DELETED", lifecycle.operation());
        assertEquals(1L, lifecycle.lifecycleVersion());
        assertEquals(deletedAt, lifecycle.deletedAt());
        assertEquals(purgeAfter, lifecycle.purgeAfter());

        // rag.issue.delete still carries an IssueEventPayload (existing AI consumer contract).
        assertInstanceOf(IssueEventPayload.class, payloadCaptor.getAllValues().get(types.indexOf("rag.issue.delete")));
    }

    @Test
    void deleteIssue_alreadyDeleted_isIdempotentNoEventNoExtension() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        // selectActiveByIdForUpdate returns null => already soft-deleted (or missing).
        when(issueMapper.selectActiveByIdForUpdate(issueId)).thenReturn(null);

        service.deleteIssue(issueId);

        // No lifecycle write, no event, no activity - purge_after is NOT extended.
        verify(issueMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verify(issueMapper, never()).deleteById(any(java.io.Serializable.class));
        verify(outboxEventPublisher, never()).publishEvent(anyString(), any());
        verify(issueActivityMapper, never()).insert(any(com.litetask.core.domain.issue.IssueActivityEntity.class));
    }

    @Test
    void restoreIssue_success_clearsLifecyclePublishesEventsAndReturnsDetail() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();

        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        when(issueMapper.selectDeletedByIdForUpdate(issueId)).thenReturn(
                makeDeletedIssue(issueId, userId, projectId, workspaceId, stateId, purgeAfter, 1L));

        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-20T10:00:00");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);

        when(projectMapper.selectById(projectId)).thenReturn(makeProject(projectId, workspaceId));
        when(workspaceMapper.selectById(workspaceId)).thenReturn(makeWorkspace(workspaceId));
        when(issueMapper.restoreById(eq(issueId), eq(now), eq(updatedAt))).thenReturn(1);

        // getIssueDetail (called at the end of restore) dependencies.
        IssueEntity restored = new IssueEntity();
        restored.setId(issueId);
        restored.setWorkspaceId(workspaceId);
        restored.setProjectId(projectId);
        restored.setTitle("Deleted issue");
        restored.setNumber(1);
        restored.setStateId(stateId);
        restored.setCreatedBy(userId);
        restored.setDeleted(false);
        when(issueMapper.selectById(issueId)).thenReturn(restored);
        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));
        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setProjectId(projectId);
        state.setName("TODO");
        when(issueStateMapper.selectById(stateId)).thenReturn(state);
        UserProfileEntity profile = new UserProfileEntity();
        profile.setUserId(userId);
        profile.setDisplayName("Tester");
        when(userProfileMapper.selectById(userId)).thenReturn(profile);
        when(issueAssigneeMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueLabelRelationMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(issueActivityMapper.selectList(any())).thenReturn(Collections.emptyList());

        IssueDetailResponse response = service.restoreIssue(issueId);

        assertNotNull(response);
        verify(issueMapper).restoreById(eq(issueId), eq(now), eq(updatedAt));

        // RESTORED is a new activity_type String value.
        ArgumentCaptor<IssueActivityEntity> activityCaptor = ArgumentCaptor.forClass(IssueActivityEntity.class);
        verify(issueActivityMapper).insert(activityCaptor.capture());
        assertEquals("RESTORED", activityCaptor.getValue().getActivityType());
        assertEquals("Deleted issue", activityCaptor.getValue().getNewValue());

        // Lifecycle restored event + RAG reindex.
        ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<String> typeCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxEventPublisher, times(2)).publishEvent(typeCaptor.capture(), payloadCaptor.capture());
        List<String> types = typeCaptor.getAllValues();
        assertTrue(types.contains("issue.restored"));
        assertTrue(types.contains("rag.issue.index"));

        ResourceLifecycleEventPayload lifecycle = (ResourceLifecycleEventPayload) payloadCaptor.getAllValues().get(types.indexOf("issue.restored"));
        assertEquals("RESTORED", lifecycle.operation());
        assertEquals(2L, lifecycle.lifecycleVersion());
        assertNull(lifecycle.deletedAt());
        assertNull(lifecycle.purgeAfter());
        assertInstanceOf(IssueEventPayload.class, payloadCaptor.getAllValues().get(types.indexOf("rag.issue.index")));
    }

    @Test
    void restoreIssue_notDeleted_throwsResourceNotFound() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));
        when(issueMapper.selectDeletedByIdForUpdate(issueId)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.restoreIssue(issueId));
        assertEquals(CoreErrorCode.RESOURCE_NOT_FOUND, ex.getErrorCode());
        verify(issueMapper, never()).restoreById(any(), any(), any());
    }

    @Test
    void restoreIssue_expired_throwsRestoreExpired() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        Instant purgeAfter = Instant.parse("2026-01-10T10:00:00Z"); // in the past
        when(issueMapper.selectDeletedByIdForUpdate(issueId)).thenReturn(
                makeDeletedIssue(issueId, userId, projectId, workspaceId, UUID.randomUUID(), purgeAfter, 1L));
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> service.restoreIssue(issueId));
        assertEquals(CoreErrorCode.RESOURCE_RESTORE_EXPIRED, ex.getErrorCode());
        verify(issueMapper, never()).restoreById(any(), any(), any());
    }

    @Test
    void restoreIssue_parentProjectDeleted_throwsParentDeleted() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        when(issueMapper.selectDeletedByIdForUpdate(issueId)).thenReturn(
                makeDeletedIssue(issueId, userId, projectId, workspaceId, UUID.randomUUID(), purgeAfter, 1L));
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        when(projectMapper.selectById(projectId)).thenReturn(null); // project soft-deleted

        BizException ex = assertThrows(BizException.class, () -> service.restoreIssue(issueId));
        assertEquals(CoreErrorCode.PARENT_RESOURCE_DELETED, ex.getErrorCode());
        verify(issueMapper, never()).restoreById(any(), any(), any());
    }

    @Test
    void restoreIssue_parentWorkspaceDeleted_throwsParentDeleted() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        when(issueMapper.selectDeletedByIdForUpdate(issueId)).thenReturn(
                makeDeletedIssue(issueId, userId, projectId, workspaceId, UUID.randomUUID(), purgeAfter, 1L));
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        when(projectMapper.selectById(projectId)).thenReturn(makeProject(projectId, workspaceId));
        when(workspaceMapper.selectById(workspaceId)).thenReturn(null); // workspace soft-deleted

        BizException ex = assertThrows(BizException.class, () -> service.restoreIssue(issueId));
        assertEquals(CoreErrorCode.PARENT_RESOURCE_DELETED, ex.getErrorCode());
        verify(issueMapper, never()).restoreById(any(), any(), any());
    }

    @Test
    void restoreIssue_nonCreatorNonAdmin_throwsForbidden() {
        UUID creator = UUID.randomUUID();
        UUID otherUser = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(otherUser, "other@example.com", "Other"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        when(issueMapper.selectDeletedByIdForUpdate(issueId)).thenReturn(
                makeDeletedIssue(issueId, creator, projectId, workspaceId, UUID.randomUUID(), purgeAfter, 1L));
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        when(projectMapper.selectById(projectId)).thenReturn(makeProject(projectId, workspaceId));
        when(workspaceMapper.selectById(workspaceId)).thenReturn(makeWorkspace(workspaceId));
        doThrow(new BizException(CoreErrorCode.FORBIDDEN))
                .when(permissionService).requireProjectRole(eq(projectId), eq(otherUser), eq(ProjectRole.PROJECT_ADMIN));

        BizException ex = assertThrows(BizException.class, () -> service.restoreIssue(issueId));
        assertEquals(CoreErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(issueMapper, never()).restoreById(any(), any(), any());
    }

    @Test
    void restoreIssue_raceExpired_throwsRestoreExpired() {
        UUID userId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "test@example.com", "Tester"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        when(issueMapper.selectDeletedByIdForUpdate(issueId)).thenReturn(
                makeDeletedIssue(issueId, userId, projectId, workspaceId, UUID.randomUUID(), purgeAfter, 1L));
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        when(projectMapper.selectById(projectId)).thenReturn(makeProject(projectId, workspaceId));
        when(workspaceMapper.selectById(workspaceId)).thenReturn(makeWorkspace(workspaceId));
        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.nowLocal()).thenReturn(LocalDateTime.parse("2026-01-20T10:00:00"));
        // restoreById returns 0: the deadline elapsed between the service check and the write.
        when(issueMapper.restoreById(eq(issueId), eq(now), any())).thenReturn(0);

        BizException ex = assertThrows(BizException.class, () -> service.restoreIssue(issueId));
        assertEquals(CoreErrorCode.RESOURCE_RESTORE_EXPIRED, ex.getErrorCode());
    }

    private IssueEntity makeDeletedIssue(UUID issueId, UUID creatorId, UUID projectId, UUID workspaceId,
                                         UUID stateId, Instant purgeAfter, long lifecycleVersion) {
        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setTitle("Deleted issue");
        issue.setNumber(1);
        issue.setStateId(stateId);
        issue.setCreatedBy(creatorId);
        issue.setDeleted(true);
        issue.setDeletedAt(Instant.parse("2026-01-15T10:00:00Z"));
        issue.setPurgeAfter(purgeAfter);
        issue.setLifecycleVersion(lifecycleVersion);
        return issue;
    }

    private ProjectEntity makeProject(UUID projectId, UUID workspaceId) {
        ProjectEntity p = new ProjectEntity();
        p.setId(projectId);
        p.setWorkspaceId(workspaceId);
        p.setIdentifier("PROJ");
        p.setDeleted(false);
        return p;
    }

    private WorkspaceEntity makeWorkspace(UUID workspaceId) {
        WorkspaceEntity w = new WorkspaceEntity();
        w.setId(workspaceId);
        w.setDeleted(false);
        return w;
    }

    @Test
    void outboxPublisherJob_retriesFailedEvents() {
        OutboxEventPublisher publisher = new OutboxEventPublisher(outboxEventMapper, rabbitTemplate, new com.fasterxml.jackson.databind.ObjectMapper(), null);
        OutboxPublisherJob job = new OutboxPublisherJob(outboxEventMapper, publisher);

        LocalOutboxEventEntity event = new LocalOutboxEventEntity();
        event.setId(UUID.randomUUID());
        event.setEventType("issue.created");
        event.setExchangeName("litetask.work.events");
        event.setRoutingKey("issue.created");
        event.setAggregateType("Issue");
        event.setAggregateId(UUID.randomUUID());
        event.setPayloadJson("{\"eventId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"issue.created\",\"payload\":{}}");
        event.setStatus("FAILED");
        event.setRetryCount(1);

        when(outboxEventMapper.selectList(any())).thenReturn(List.of(event));
        when(outboxEventMapper.selectById(event.getId())).thenReturn(event);

        // Complete the correlated publisher confirm that gates the PUBLISHED transition.
        doAnswer(invocation -> {
            org.springframework.amqp.rabbit.connection.CorrelationData correlationData = invocation.getArgument(4);
            correlationData.getFuture().complete(
                    new org.springframework.amqp.rabbit.connection.CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class),
                any(org.springframework.amqp.core.MessagePostProcessor.class),
                any(org.springframework.amqp.rabbit.connection.CorrelationData.class));

        job.publishPendingEvents();

        // Verify event updated to PUBLISHED (not PROCESSED)
        ArgumentCaptor<LocalOutboxEventEntity> updateCaptor = ArgumentCaptor.forClass(LocalOutboxEventEntity.class);
        verify(outboxEventMapper).updateById(updateCaptor.capture());
        assertEquals("PUBLISHED", updateCaptor.getValue().getStatus());
        assertNotNull(updateCaptor.getValue().getPublishedAt());
    }

    @Test
    void outboxPublisher_marksDeadAfterMaxRetries() {
        OutboxEventPublisher publisher = new OutboxEventPublisher(outboxEventMapper, rabbitTemplate, new com.fasterxml.jackson.databind.ObjectMapper(), null);

        LocalOutboxEventEntity event = new LocalOutboxEventEntity();
        event.setId(UUID.randomUUID());
        event.setEventType("issue.created");
        event.setExchangeName("litetask.work.events");
        event.setRoutingKey("issue.created");
        event.setAggregateType("Issue");
        event.setAggregateId(UUID.randomUUID());
        event.setPayloadJson("{\"eventId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"issue.created\",\"payload\":{}}");
        event.setStatus("FAILED");
        event.setRetryCount(4); // Next failure will be 5th retry

        when(outboxEventMapper.selectById(event.getId())).thenReturn(event);

        // Mock rabbit template failure (the correlated-confirm overload is used).
        doThrow(new RuntimeException("Connection refused"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class),
                        any(org.springframework.amqp.core.MessagePostProcessor.class),
                        any(org.springframework.amqp.rabbit.connection.CorrelationData.class));

        publisher.deliverEvent(event.getId());

        // Verify event updated to DEAD
        ArgumentCaptor<LocalOutboxEventEntity> updateCaptor = ArgumentCaptor.forClass(LocalOutboxEventEntity.class);
        verify(outboxEventMapper).updateById(updateCaptor.capture());
        assertEquals("DEAD", updateCaptor.getValue().getStatus());
        assertEquals(5, updateCaptor.getValue().getRetryCount());
        assertNotNull(updateCaptor.getValue().getLastError());
    }
}
