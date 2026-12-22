package com.litetask.core.integration;

import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.project.ProjectApplicationService;
import com.litetask.core.application.workspace.WorkspaceApplicationService;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.dto.response.ProjectMemberResponse;
import com.litetask.core.dto.response.UserCandidateResponse;
import com.litetask.core.dto.response.WorkspaceMemberResponse;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.UserProfileMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMemberMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for member-search SQL: the workspace/project member-candidate queries and the
 * workspace/project member-list keyword queries. These exercise the cross-schema SQL
 * (identity.users_auth JOIN core.user_profiles), the candidate-filtering logic (NOT EXISTS against
 * workspace_members / project_members), and the case-insensitive (ILIKE) keyword search with the
 * {@code ::text} cast that is required under the {@code stringtype=unspecified} JDBC setting. Extends
 * {@link BaseIntegrationTest} which brings up a Postgres container with Flyway (the test-only V900
 * migration creates the identity schema + users_auth table that the core migrations do not) and
 * excludes RabbitAutoConfig so no live broker is required. {@code @Transactional} rolls back each
 * method so candidate counts stay isolated.
 */
@Transactional
class MemberSearchIntegrationTest extends BaseIntegrationTest {

    @Autowired private WorkspaceApplicationService workspaceApplicationService;
    @Autowired private ProjectApplicationService projectApplicationService;
    @Autowired private WorkspaceMapper workspaceMapper;
    @Autowired private WorkspaceMemberMapper workspaceMemberMapper;
    @Autowired private ProjectMapper projectMapper;
    @Autowired private ProjectMemberMapper projectMemberMapper;
    @Autowired private UserProfileMapper userProfileMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void workspaceCandidates_excludesExistingMembersAndInactive() {
        UUID wsId = insertWorkspace();
        UUID userA = insertUserAuth("alice@example.com", "Alice", "ACTIVE", null);
        UUID userB = insertUserAuth("bob@example.com", "Bob", "ACTIVE", null);
        UUID userC = insertUserAuth("cara@example.com", "Cara", "DISABLED", null);
        insertWorkspaceMember(wsId, userB, WorkspaceRole.MEMBER);

        PageResult<UserCandidateResponse> result =
                workspaceApplicationService.listWorkspaceMemberCandidates(wsId, 1, 20, null);

        List<UUID> ids = result.getItems().stream().map(UserCandidateResponse::userId).toList();
        assertThat(ids).contains(userA);
        assertThat(ids).doesNotContain(userB, userC);
    }

    @Test
    void workspaceCandidates_keywordMatchesEmail() {
        UUID wsId = insertWorkspace();
        UUID userA = insertUserAuth("alice@example.com", "Alice", "ACTIVE", null);

        PageResult<UserCandidateResponse> result =
                workspaceApplicationService.listWorkspaceMemberCandidates(wsId, 1, 20, "alice");

        List<UUID> ids = result.getItems().stream().map(UserCandidateResponse::userId).toList();
        assertThat(ids).contains(userA);
    }

    @Test
    void workspaceCandidates_keywordMatchesProfileDisplayName_andCoalesces() {
        UUID wsId = insertWorkspace();
        // users_auth.display_name is "Unknown" but the profile overrides it via COALESCE.
        UUID user = insertUserAuth("prof@example.com", "Unknown", "ACTIVE", null);
        insertProfile(user, "Alice Zhang", null);

        PageResult<UserCandidateResponse> result =
                workspaceApplicationService.listWorkspaceMemberCandidates(wsId, 1, 20, "zhang");

        List<UserCandidateResponse> matches = result.getItems().stream()
                .filter(c -> c.userId().equals(user)).toList();
        assertThat(matches).hasSize(1);
        assertThat(matches.get(0).displayName()).isEqualTo("Alice Zhang");
    }

    @Test
    void projectCandidates_onlyWorkspaceMembers_excludesProjectMembers() {
        UUID wsId = insertWorkspace();
        UUID userA = insertUserAuth("alice@example.com", "Alice", "ACTIVE", null);
        UUID userB = insertUserAuth("bob@example.com", "Bob", "ACTIVE", null);
        UUID userC = insertUserAuth("cara@example.com", "Cara", "ACTIVE", null);
        insertWorkspaceMember(wsId, userA, WorkspaceRole.MEMBER);
        insertWorkspaceMember(wsId, userC, WorkspaceRole.MEMBER);
        // userB is intentionally NOT a workspace member.

        UUID projectId = insertProject(wsId);
        insertProjectMember(projectId, userC, ProjectRole.VIEWER);

        PageResult<UserCandidateResponse> result =
                projectApplicationService.listProjectMemberCandidates(projectId, 1, 20, null);

        List<UUID> ids = result.getItems().stream().map(UserCandidateResponse::userId).toList();
        assertThat(ids).contains(userA);
        assertThat(ids).doesNotContain(userB, userC);
    }

    @Test
    void workspaceCandidates_paginationCorrect() {
        UUID wsId = insertWorkspace();
        insertUserAuth("u1@example.com", "U1", "ACTIVE", null);
        insertUserAuth("u2@example.com", "U2", "ACTIVE", null);
        insertUserAuth("u3@example.com", "U3", "ACTIVE", null);

        PageResult<UserCandidateResponse> page1 =
                workspaceApplicationService.listWorkspaceMemberCandidates(wsId, 1, 2, null);

        assertThat(page1.getItems()).hasSize(2);
        assertThat(page1.getTotal()).isEqualTo(3);
        assertThat(page1.isHasNext()).isTrue();
    }

    @Test
    void projectCandidates_excludesProjectMembers() {
        UUID wsId = insertWorkspace();
        UUID u1 = insertUserAuth("u1@example.com", "U1", "ACTIVE", null);
        UUID u2 = insertUserAuth("u2@example.com", "U2", "ACTIVE", null);
        UUID u3 = insertUserAuth("u3@example.com", "U3", "ACTIVE", null);
        insertWorkspaceMember(wsId, u1, WorkspaceRole.MEMBER);
        insertWorkspaceMember(wsId, u2, WorkspaceRole.MEMBER);
        insertWorkspaceMember(wsId, u3, WorkspaceRole.MEMBER);

        UUID projectId = insertProject(wsId);
        insertProjectMember(projectId, u1, ProjectRole.VIEWER);

        PageResult<UserCandidateResponse> result =
                projectApplicationService.listProjectMemberCandidates(projectId, 1, 20, null);

        List<UUID> ids = result.getItems().stream().map(UserCandidateResponse::userId).toList();
        assertThat(ids).containsExactlyInAnyOrder(u2, u3);
    }

    @Test
    void candidateResponse_buildsAvatarUrl() {
        UUID wsId = insertWorkspace();
        UUID avatarFileId = UUID.randomUUID();
        UUID user = insertUserAuth("avatar@example.com", "Avatar", "ACTIVE", avatarFileId);

        PageResult<UserCandidateResponse> result =
                workspaceApplicationService.listWorkspaceMemberCandidates(wsId, 1, 20, null);

        Optional<UserCandidateResponse> match = result.getItems().stream()
                .filter(c -> c.userId().equals(user)).findFirst();
        assertThat(match).isPresent();
        assertThat(match.get().avatarUrl()).isEqualTo("/api/v1/files/download/" + avatarFileId);
    }

    // --- member-list keyword search (ILIKE + ::text regression coverage) ---

    @Test
    void listWorkspaceMembers_keywordSearch_isCaseInsensitive_andCoalesces() {
        UUID wsId = insertWorkspace();
        UUID owner = insertUserAuth("owner@example.com", "Owner", "ACTIVE", null);
        insertWorkspaceMember(wsId, owner, WorkspaceRole.OWNER);
        // users_auth.display_name is "Unknown" but the profile overrides it via COALESCE.
        UUID alice = insertUserAuth("Alice@Example.COM", "Unknown", "ACTIVE", null);
        insertProfile(alice, "Alice Zhang", null);
        insertWorkspaceMember(wsId, alice, WorkspaceRole.MEMBER);

        // case-insensitive email match: "ALICE" matches "Alice@Example.COM"
        PageResult<WorkspaceMemberResponse> byEmail =
                workspaceApplicationService.listWorkspaceMembers(wsId, 1, 20, "ALICE");
        List<UUID> emailIds = byEmail.getItems().stream().map(WorkspaceMemberResponse::userId).toList();
        assertThat(emailIds).contains(alice);

        // case-insensitive profile display_name match via COALESCE: "ZHANG" matches "Alice Zhang"
        PageResult<WorkspaceMemberResponse> byName =
                workspaceApplicationService.listWorkspaceMembers(wsId, 1, 20, "ZHANG");
        Optional<WorkspaceMemberResponse> match = byName.getItems().stream()
                .filter(m -> m.userId().equals(alice)).findFirst();
        assertThat(match).isPresent();
        assertThat(match.get().displayName()).isEqualTo("Alice Zhang");
    }

    @Test
    void listProjectMembers_keywordSearch_isCaseInsensitive_andCoalesces() {
        UUID wsId = insertWorkspace();
        UUID owner = insertUserAuth("owner@example.com", "Owner", "ACTIVE", null);
        insertWorkspaceMember(wsId, owner, WorkspaceRole.MEMBER);
        UUID projectId = insertProject(wsId);
        insertProjectMember(projectId, owner, ProjectRole.PROJECT_ADMIN);

        UUID bob = insertUserAuth("Bob@Example.COM", "Unknown", "ACTIVE", null);
        insertProfile(bob, "Bob Zhang", null);
        insertWorkspaceMember(wsId, bob, WorkspaceRole.MEMBER);
        insertProjectMember(projectId, bob, ProjectRole.VIEWER);

        PageResult<ProjectMemberResponse> byEmail =
                projectApplicationService.listProjectMembers(projectId, 1, 20, "BOB");
        List<UUID> emailIds = byEmail.getItems().stream().map(ProjectMemberResponse::userId).toList();
        assertThat(emailIds).contains(bob);

        PageResult<ProjectMemberResponse> byName =
                projectApplicationService.listProjectMembers(projectId, 1, 20, "ZHANG");
        Optional<ProjectMemberResponse> match = byName.getItems().stream()
                .filter(m -> m.userId().equals(bob)).findFirst();
        assertThat(match).isPresent();
        assertThat(match.get().displayName()).isEqualTo("Bob Zhang");
    }

    // --- helpers ---

    private UUID insertUserAuth(String email, String displayName, String status, UUID avatarFileId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO identity.users_auth (id, email, password_hash, display_name, status, avatar_file_id, timezone, locale, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), now())",
                id, email, "hash", displayName, status, avatarFileId, "UTC", "en");
        return id;
    }

    private void insertProfile(UUID userId, String displayName, UUID avatarFileId) {
        UserProfileEntity p = new UserProfileEntity();
        p.setUserId(userId);
        p.setDisplayName(displayName);
        p.setAvatarFileId(avatarFileId);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        userProfileMapper.insert(p);
    }

    private UUID insertWorkspace() {
        WorkspaceEntity w = new WorkspaceEntity();
        w.setId(UUID.randomUUID());
        w.setName("Test WS " + UUID.randomUUID());
        w.setOwnerId(UUID.randomUUID());
        w.setDeleted(false);
        w.setCreatedAt(LocalDateTime.now());
        w.setUpdatedAt(LocalDateTime.now());
        workspaceMapper.insert(w);
        return w.getId();
    }

    private UUID insertWorkspaceMember(UUID workspaceId, UUID userId, WorkspaceRole role) {
        WorkspaceMemberEntity m = new WorkspaceMemberEntity();
        m.setId(UUID.randomUUID());
        m.setWorkspaceId(workspaceId);
        m.setUserId(userId);
        m.setRole(role);
        m.setCreatedAt(LocalDateTime.now());
        m.setUpdatedAt(LocalDateTime.now());
        workspaceMemberMapper.insert(m);
        return m.getId();
    }

    private UUID insertProject(UUID workspaceId) {
        ProjectEntity p = new ProjectEntity();
        p.setId(UUID.randomUUID());
        p.setWorkspaceId(workspaceId);
        p.setName("Test Proj " + UUID.randomUUID());
        p.setIdentifier(UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase());
        p.setStatus("ACTIVE");
        p.setIssueNumberCounter(0);
        p.setDeleted(false);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        projectMapper.insert(p);
        return p.getId();
    }

    private UUID insertProjectMember(UUID projectId, UUID userId, ProjectRole role) {
        ProjectMemberEntity m = new ProjectMemberEntity();
        m.setId(UUID.randomUUID());
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole(role);
        m.setCreatedAt(LocalDateTime.now());
        m.setUpdatedAt(LocalDateTime.now());
        projectMemberMapper.insert(m);
        return m.getId();
    }
}
