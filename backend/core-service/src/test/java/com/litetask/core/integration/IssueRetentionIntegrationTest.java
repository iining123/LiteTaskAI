package com.litetask.core.integration;

import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.issue.IssueApplicationService;
import com.litetask.core.application.issue.IssueQueryService;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.dto.response.IssueDetailResponse;
import com.litetask.core.dto.response.IssueListItemResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.UserProfileMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Service-level integration test for the Issue recoverable-delete flow (task card B): delete ->
 * normal reads hide it -> trash lists it -> restore -> normal reads see it again, all driven by the
 * injected {@link com.litetask.common.db.retention.RetentionClock} against a real PostgreSQL.
 *
 * <p>Also asserts (requirement 7) that the lifecycle outbox events ({@code issue.deleted} /
 * {@code issue.restored}) are persisted with {@code aggregate_type = "Issue"} (never "Unknown") and
 * the correct workspace / project / actor metadata - proving the
 * {@code ResourceLifecycleEventPayload} branch in {@code OutboxEventPublisher} is reached.
 *
 * <p>{@code @Transactional} rolls back each method. The {@code AFTER_COMMIT} outbox delivery
 * listener therefore never fires (no commit), which is exactly what we want: the outbox ROW is
 * still inserted inside the transaction so we can assert on it, and the mocked RabbitTemplate is
 * never invoked. The mocked {@code RedisTemplate} (from {@link BaseIntegrationTest}) is stubbed to
 * make the permission cache a no-op so {@code PermissionServiceImpl} falls through to the real
 * {@code project_members} row.
 */
@Transactional
class IssueRetentionIntegrationTest extends BaseIntegrationTest {

    @Autowired private IssueApplicationService issueApplicationService;
    @Autowired private IssueQueryService issueQueryService;
    @Autowired private IssueMapper issueMapper;
    @Autowired private WorkspaceMapper workspaceMapper;
    @Autowired private ProjectMapper projectMapper;
    @Autowired private ProjectMemberMapper projectMemberMapper;
    @Autowired private UserProfileMapper userProfileMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private RedisTemplate<String, Object> redisTemplate;

    private ValueOperations<String, Object> valueOps;

    @BeforeEach
    void stubPermissionCache() {
        // BaseIntegrationTest @MockBeans RedisTemplate; make opsForValue() return a no-op mock so
        // PermissionCache.get* returns null (cache miss -> DB lookup) and set* is a no-op.
        valueOps = Mockito.mock(ValueOperations.class);
        Mockito.when(redisTemplate.opsForValue()).thenReturn(valueOps);
    }

    @AfterEach
    void clearContext() {
        UserContextHolder.clear();
    }

    @Test
    void deleteHidesFromNormalReads_trashListsIt_restoreRevivesIt_andOutboxMetadataIsTyped() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        insertProjectMember(projectId, userId, ProjectRole.PROJECT_ADMIN);
        insertProfile(userId, "Tester");
        UUID issueId = insertIssue(projectId, workspaceId, userId);

        UserContextHolder.set(new CurrentUser(userId, "tester@example.com", "Tester"));

        // --- delete ---
        issueApplicationService.deleteIssue(issueId);

        // Lifecycle outbox event is typed (NOT "Unknown") and carries scope metadata.
        assertOutboxMetadata(issueId, "issue.deleted", "Issue", workspaceId, projectId, userId);
        // No outbox row for this aggregate may be Unknown (requirement 7).
        assertThat(outboxAggregateTypes(issueId)).doesNotContain("Unknown");

        // Normal detail/list hide the deleted issue (requirement 8: not readable via normal APIs,
        // which is also what ai-service's AiCoreClient combination calls rely on).
        BizException notFound = assertThrows(BizException.class,
                () -> issueApplicationService.getIssueDetail(issueId));
        assertThat(notFound.getErrorCode()).isEqualTo(CoreErrorCode.RESOURCE_NOT_FOUND);

        PageResult<IssueListItemResponse> page = issueQueryService.getIssuesPage(
                projectId, null, null, null, null, null, null, null, null, 1, 50, null);
        assertThat(page.getItems()).extracting(IssueListItemResponse::id).doesNotContain(issueId);

        // --- trash lists it ---
        PageResult<TrashItemResponse> trash = issueQueryService.getIssueTrashPage(projectId, 1, 50);
        assertThat(trash.getItems()).extracting(TrashItemResponse::resourceId).contains(issueId);
        TrashItemResponse trashItem = trash.getItems().stream()
                .filter(i -> issueId.equals(i.resourceId())).findFirst().orElseThrow();
        assertThat(trashItem.restorable()).isTrue();
        assertThat(trashItem.purgeAfter()).isNotNull();
        assertThat(trashItem.deletedBy()).isEqualTo(userId);

        // --- restore (creator) ---
        IssueDetailResponse restored = issueApplicationService.restoreIssue(issueId);
        assertThat(restored.id()).isEqualTo(issueId);

        // Restored lifecycle outbox event is also typed.
        assertOutboxMetadata(issueId, "issue.restored", "Issue", workspaceId, projectId, userId);

        // Normal reads see the issue again.
        IssueDetailResponse detail = issueApplicationService.getIssueDetail(issueId);
        assertThat(detail.id()).isEqualTo(issueId);
        PageResult<IssueListItemResponse> pageAfter = issueQueryService.getIssuesPage(
                projectId, null, null, null, null, null, null, null, null, 1, 50, null);
        assertThat(pageAfter.getItems()).extracting(IssueListItemResponse::id).contains(issueId);

        // RESTORED activity was written as a String activity_type.
        Integer restoredActivities = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM issue_activities WHERE issue_id = ? AND activity_type = 'RESTORED'",
                Integer.class, issueId);
        assertThat(restoredActivities).isEqualTo(1);
    }

    @Test
    void restoreExpired_throws410Code() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        insertProjectMember(projectId, userId, ProjectRole.PROJECT_ADMIN);
        UUID issueId = insertIssue(projectId, workspaceId, userId);
        UserContextHolder.set(new CurrentUser(userId, "tester@example.com", "Tester"));

        // Soft-delete with a purge deadline already in the past (CHECK allows purge_after >= deleted_at).
        issueMapper.softDeleteById(issueId, userId,
                java.time.Instant.parse("2026-01-01T00:00:00Z"),
                java.time.Instant.parse("2026-01-02T00:00:00Z"),
                LocalDateTime.parse("2026-01-01T00:00:00"));

        BizException ex = assertThrows(BizException.class, () -> issueApplicationService.restoreIssue(issueId));
        // RESOURCE_RESTORE_EXPIRED -> HttpStatusAware -> HTTP 410 (asserted at the controller layer
        // in IssueControllerTest; here we assert the business code the handler maps from).
        assertThat(ex.getErrorCode()).isEqualTo(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        assertThat(ex.getErrorCode().getCode()).isEqualTo(410001);
    }

    // --- assertions ---

    private void assertOutboxMetadata(UUID issueId, String eventType, String aggregateType,
                                      UUID workspaceId, UUID projectId, UUID actorId) {
        java.util.Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT aggregate_type, workspace_id, project_id, actor_id FROM local_outbox_events "
                        + "WHERE aggregate_id = ? AND event_type = ?",
                issueId, eventType);
        assertThat(row.get("aggregate_type")).isEqualTo(aggregateType);
        assertThat(row.get("workspace_id")).isEqualTo(workspaceId);
        assertThat(row.get("project_id")).isEqualTo(projectId);
        assertThat(row.get("actor_id")).isEqualTo(actorId);
    }

    private List<String> outboxAggregateTypes(UUID issueId) {
        return jdbcTemplate.queryForList(
                "SELECT aggregate_type FROM local_outbox_events WHERE aggregate_id = ?",
                String.class, issueId);
    }

    // --- helpers ---

    private UUID insertWorkspace() {
        WorkspaceEntity w = new WorkspaceEntity();
        w.setId(UUID.randomUUID());
        w.setName("WS " + UUID.randomUUID());
        w.setOwnerId(UUID.randomUUID());
        w.setDeleted(false);
        w.setCreatedAt(LocalDateTime.now());
        w.setUpdatedAt(LocalDateTime.now());
        workspaceMapper.insert(w);
        return w.getId();
    }

    private UUID insertProject(UUID workspaceId) {
        ProjectEntity p = new ProjectEntity();
        p.setId(UUID.randomUUID());
        p.setWorkspaceId(workspaceId);
        p.setName("Proj " + UUID.randomUUID());
        p.setIdentifier(UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase());
        p.setStatus("ACTIVE");
        p.setIssueNumberCounter(0);
        p.setDeleted(false);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        projectMapper.insert(p);
        return p.getId();
    }

    private void insertProjectMember(UUID projectId, UUID userId, ProjectRole role) {
        var m = new com.litetask.core.domain.project.ProjectMemberEntity();
        m.setId(UUID.randomUUID());
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole(role);
        m.setCreatedAt(LocalDateTime.now());
        m.setUpdatedAt(LocalDateTime.now());
        projectMemberMapper.insert(m);
    }

    private void insertProfile(UUID userId, String displayName) {
        UserProfileEntity p = new UserProfileEntity();
        p.setUserId(userId);
        p.setDisplayName(displayName);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        userProfileMapper.insert(p);
    }

    private UUID insertIssue(UUID projectId, UUID workspaceId, UUID createdBy) {
        IssueEntity issue = new IssueEntity();
        issue.setId(UUID.randomUUID());
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setNumber(1);
        issue.setTitle("Issue " + UUID.randomUUID());
        issue.setStateId(UUID.randomUUID());
        issue.setPriority("MEDIUM");
        issue.setCreatedBy(createdBy);
        issue.setDeleted(false);
        issueMapper.insert(issue);
        return issue.getId();
    }
}
