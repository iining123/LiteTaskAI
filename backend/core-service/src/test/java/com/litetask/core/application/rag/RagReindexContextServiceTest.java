package com.litetask.core.application.rag;

import com.litetask.common.security.CurrentUser;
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
import com.litetask.core.infrastructure.mapper.IssueAssigneeMapper;
import com.litetask.core.infrastructure.mapper.IssueCommentMapper;
import com.litetask.core.infrastructure.mapper.IssueLabelMapper;
import com.litetask.core.infrastructure.mapper.IssueLabelRelationMapper;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import com.litetask.core.infrastructure.mapper.IssueStateMapper;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.UserProfileMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RagReindexContextService} (blocking issue #3): the workspace-scope reindex context is
 * authorized once as the workspace OWNER/ADMIN (NOT per-project membership) and assembles the FULL
 * Issue/Comment RAG context (content, not just ids) so ai-service can index without the
 * membership-gated per-issue detail fetch.
 */
class RagReindexContextServiceTest {

    private PermissionService permissionService;
    private ProjectMapper projectMapper;
    private IssueMapper issueMapper;
    private IssueCommentMapper issueCommentMapper;
    private IssueStateMapper issueStateMapper;
    private IssueAssigneeMapper issueAssigneeMapper;
    private IssueLabelRelationMapper issueLabelRelationMapper;
    private IssueLabelMapper issueLabelMapper;
    private UserProfileMapper userProfileMapper;
    private RagReindexContextService service;
    private final UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        UserContextHolder.set(new CurrentUser(userId, "u@example.com", "U"));
        permissionService = mock(PermissionService.class);
        projectMapper = mock(ProjectMapper.class);
        issueMapper = mock(IssueMapper.class);
        issueCommentMapper = mock(IssueCommentMapper.class);
        issueStateMapper = mock(IssueStateMapper.class);
        issueAssigneeMapper = mock(IssueAssigneeMapper.class);
        issueLabelRelationMapper = mock(IssueLabelRelationMapper.class);
        issueLabelMapper = mock(IssueLabelMapper.class);
        userProfileMapper = mock(UserProfileMapper.class);
        service = new RagReindexContextService(permissionService, projectMapper, issueMapper,
                issueCommentMapper, issueStateMapper, issueAssigneeMapper, issueLabelRelationMapper,
                issueLabelMapper, userProfileMapper);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void requiresWorkspaceOwnerOrAdmin() {
        UUID ws = UUID.randomUUID();
        when(projectMapper.selectActiveByWorkspace(any())).thenReturn(List.of());

        service.getWorkspaceReindexContext(ws);

        // Authorized once as workspace OWNER/ADMIN - NOT per-project membership (blocking issue #3).
        verify(permissionService).requireWorkspaceRole(eq(ws), eq(userId),
                eq(WorkspaceRole.OWNER), eq(WorkspaceRole.ADMIN));
    }

    @Test
    void assemblesFullIssueAndCommentContextGroupedByProject() {
        UUID ws = UUID.randomUUID();
        UUID projA = UUID.randomUUID();
        UUID projB = UUID.randomUUID();
        UUID issueA = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();
        UUID assigneeUser = UUID.randomUUID();
        UUID labelId = UUID.randomUUID();
        UUID commentA = UUID.randomUUID();
        UUID commentAuthor = UUID.randomUUID();

        ProjectEntity pA = new ProjectEntity();
        pA.setId(projA);
        pA.setWorkspaceId(ws);
        pA.setIdentifier("APP");
        ProjectEntity pB = new ProjectEntity();
        pB.setId(projB);
        pB.setWorkspaceId(ws);
        pB.setIdentifier("WEB");
        when(projectMapper.selectActiveByWorkspace(ws)).thenReturn(List.of(pA, pB));

        IssueEntity issue = new IssueEntity();
        issue.setId(issueA);
        issue.setWorkspaceId(ws);
        issue.setProjectId(projA);
        issue.setNumber(1);
        issue.setTitle("Add login");
        issue.setDescription("desc");
        issue.setStateId(stateId);
        issue.setPriority("HIGH");
        when(issueMapper.selectActiveByProjectIds(any())).thenReturn(List.of(issue));

        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setName("TODO");
        when(issueStateMapper.selectActiveByIds(any())).thenReturn(List.of(state));

        IssueAssigneeEntity assignee = new IssueAssigneeEntity();
        assignee.setIssueId(issueA);
        assignee.setUserId(assigneeUser);
        when(issueAssigneeMapper.selectByIssueIds(any())).thenReturn(List.of(assignee));

        IssueLabelRelationEntity rel = new IssueLabelRelationEntity();
        rel.setIssueId(issueA);
        rel.setLabelId(labelId);
        when(issueLabelRelationMapper.selectByIssueIds(any())).thenReturn(List.of(rel));

        IssueLabelEntity label = new IssueLabelEntity();
        label.setId(labelId);
        label.setName("bug");
        when(issueLabelMapper.selectActiveByIds(any())).thenReturn(List.of(label));

        IssueCommentEntity comment = new IssueCommentEntity();
        comment.setId(commentA);
        comment.setIssueId(issueA);
        comment.setWorkspaceId(ws);
        comment.setProjectId(projA);
        comment.setContent("looks good");
        comment.setCreatedBy(commentAuthor);
        comment.setCreatedAt(LocalDateTime.parse("2026-07-20T10:00:00"));
        when(issueCommentMapper.selectActiveByIssueIds(any())).thenReturn(List.of(comment));

        UserProfileEntity assigneeProfile = new UserProfileEntity();
        assigneeProfile.setUserId(assigneeUser);
        assigneeProfile.setDisplayName("Alice");
        UserProfileEntity authorProfile = new UserProfileEntity();
        authorProfile.setUserId(commentAuthor);
        authorProfile.setDisplayName("Bob");
        when(userProfileMapper.selectByUserIds(any())).thenReturn(List.of(assigneeProfile, authorProfile));

        WorkspaceReindexContextResponse resp = service.getWorkspaceReindexContext(ws);

        assertThat(resp.projects()).hasSize(2);
        WorkspaceReindexContextResponse.ProjectReindexContext a = resp.projects().stream()
                .filter(p -> p.projectId().equals(projA)).findFirst().orElseThrow();
        assertThat(a.identifier()).isEqualTo("APP");
        assertThat(a.issues()).hasSize(1);
        WorkspaceReindexContextResponse.IssueRagContext i = a.issues().get(0);
        assertThat(i.issueId()).isEqualTo(issueA);
        assertThat(i.issueKey()).isEqualTo("APP-1");
        assertThat(i.title()).isEqualTo("Add login");
        assertThat(i.stateName()).isEqualTo("TODO");
        assertThat(i.priority()).isEqualTo("HIGH");
        assertThat(i.assigneeNames()).containsExactly("Alice");
        assertThat(i.labelNames()).containsExactly("bug");
        assertThat(a.comments()).hasSize(1);
        WorkspaceReindexContextResponse.CommentRagContext c = a.comments().get(0);
        assertThat(c.commentId()).isEqualTo(commentA);
        assertThat(c.issueKey()).isEqualTo("APP-1");
        assertThat(c.issueTitle()).isEqualTo("Add login");
        assertThat(c.authorName()).isEqualTo("Bob");
        assertThat(c.content()).isEqualTo("looks good");
        // projB has no issues/comments.
        WorkspaceReindexContextResponse.ProjectReindexContext b = resp.projects().stream()
                .filter(p -> p.projectId().equals(projB)).findFirst().orElseThrow();
        assertThat(b.issues()).isEmpty();
        assertThat(b.comments()).isEmpty();
    }

    @Test
    void emptyWorkspaceReturnsEmptyWithoutQueryingIssuesOrComments() {
        UUID ws = UUID.randomUUID();
        when(projectMapper.selectActiveByWorkspace(ws)).thenReturn(List.of());

        WorkspaceReindexContextResponse resp = service.getWorkspaceReindexContext(ws);

        assertThat(resp.projects()).isEmpty();
        verify(issueMapper, never()).selectActiveByProjectIds(any());
        verify(issueCommentMapper, never()).selectActiveByIssueIds(any());
    }
}
