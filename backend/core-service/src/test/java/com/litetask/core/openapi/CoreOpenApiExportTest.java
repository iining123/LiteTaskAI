package com.litetask.core.openapi;

import com.litetask.core.infrastructure.mapper.*;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M15-5: exports the core-service OpenAPI document to docs/api/openapi/core-openapi.json.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=" +
                "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration," +
                "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration," +
                "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration," +
                "org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration"
})
class CoreOpenApiExportTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean private UserProfileMapper userProfileMapper;
    @MockBean private WorkspaceMapper workspaceMapper;
    @MockBean private WorkspaceMemberMapper workspaceMemberMapper;
    @MockBean private ProjectMapper projectMapper;
    @MockBean private ProjectMemberMapper projectMemberMapper;
    @MockBean private UserCandidateMapper userCandidateMapper;
    @MockBean private IssueStateMapper issueStateMapper;
    @MockBean private IssueMapper issueMapper;
    @MockBean private IssueLabelMapper issueLabelMapper;
    @MockBean private IssueAssigneeMapper issueAssigneeMapper;
    @MockBean private IssueLabelRelationMapper issueLabelRelationMapper;
    @MockBean private IssueActivityMapper issueActivityMapper;
    @MockBean private IssueCommentMapper issueCommentMapper;
    @MockBean private CommentMentionMapper commentMentionMapper;
    @MockBean private CommentReactionMapper commentReactionMapper;
    @MockBean private IssueSubscriberMapper issueSubscriberMapper;
    @MockBean private LocalOutboxEventMapper localOutboxEventMapper;
    @MockBean private CoreConsumedEventMapper coreConsumedEventMapper;
    @MockBean private com.litetask.core.infrastructure.mapper.RetentionPurgeMapper retentionPurgeMapper;
    @MockBean private RabbitTemplate rabbitTemplate;
    @MockBean private RedisTemplate<String, Object> redisTemplate;

    @Test
    void exportOpenApiToDocsFolder() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");

        Path out = resolveDocsPath("core-openapi.json");
        Files.createDirectories(out.getParent());
        // Normalize springdoc's RANDOM_PORT server URL to the canonical dev port — see
        // InfraOpenApiExportTest for the rationale.
        String normalized = response.getBody().replaceAll(
                "\"url\"\\s*:\\s*\"http://localhost:\\d+\"",
                "\"url\":\"http://localhost:8082\"");
        Files.writeString(out, normalized);
    }

    /**
     * Contract test: the recoverable-delete trash / restore endpoints must be present in the
     * exported OpenAPI document (task card B / plan §12.3). Asserts the path templates exist and
     * the new TrashItemResponse schema is referenced, so a renamed or dropped endpoint fails.
     */
    @Test
    void trashAndRestoreEndpointsArePresentInOpenApi() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body).contains("/api/v1/projects/{projectId}/issues/trash");
        assertThat(body).contains("/api/v1/issues/{issueId}/restore");
        // Workspace + Project recoverable-delete trash / restore (task card B extension).
        assertThat(body).contains("/api/v1/workspaces/trash");
        assertThat(body).contains("/api/v1/workspaces/{workspaceId}/restore");
        assertThat(body).contains("/api/v1/workspaces/{workspaceId}/projects/trash");
        assertThat(body).contains("/api/v1/projects/{projectId}/restore");
        // Comment / State / Label recoverable-delete trash / restore (increment 2).
        assertThat(body).contains("/api/v1/issues/{issueId}/comments/trash");
        assertThat(body).contains("/api/v1/comments/{commentId}/restore");
        assertThat(body).contains("/api/v1/projects/{projectId}/issue-states/trash");
        assertThat(body).contains("/api/v1/issue-states/{stateId}/restore");
        assertThat(body).contains("/api/v1/projects/{projectId}/issue-labels/trash");
        assertThat(body).contains("/api/v1/issue-labels/{labelId}/restore");
        assertThat(body).contains("TrashItemResponse");
        // The restore endpoints must explicitly declare the recoverable-delete error codes
        // (plan §6.5): 403 forbidden, 404 not in trash, 409 parent deleted, 410 window expired.
        assertThat(body).contains("\"403\"");
        assertThat(body).contains("\"404\"");
        assertThat(body).contains("\"409\"");
        assertThat(body).contains("\"410\"");
    }

    private static Path resolveDocsPath(String filename) {
        Path cwd = Paths.get("").toAbsolutePath();
        Path repoRoot = "core-service".equals(cwd.getFileName().toString())
                ? cwd.getParent() : cwd;
        return repoRoot.resolve("docs/api/openapi").resolve(filename);
    }
}
