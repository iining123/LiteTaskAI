package com.litetask.core;

import com.litetask.common.file.StorageProperties;
import com.litetask.core.infrastructure.mapper.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.data.redis.core.RedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=" +
                "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration," +
                "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration," +
                "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration," +
                "org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration"
})
class CoreApplicationTests {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private StorageProperties storageProperties;

    @MockBean
    private UserProfileMapper userProfileMapper;

    @MockBean
    private WorkspaceMapper workspaceMapper;

    @MockBean
    private WorkspaceMemberMapper workspaceMemberMapper;

    @MockBean
    private ProjectMapper projectMapper;

    @MockBean
    private ProjectMemberMapper projectMemberMapper;

    @MockBean
    private UserCandidateMapper userCandidateMapper;

    @MockBean
    private IssueStateMapper issueStateMapper;

    @MockBean
    private IssueMapper issueMapper;

    @MockBean
    private IssueLabelMapper issueLabelMapper;

    @MockBean
    private IssueAssigneeMapper issueAssigneeMapper;

    @MockBean
    private IssueLabelRelationMapper issueLabelRelationMapper;

    @MockBean
    private IssueActivityMapper issueActivityMapper;

    @MockBean
    private IssueCommentMapper issueCommentMapper;

    @MockBean
    private CommentMentionMapper commentMentionMapper;

    @MockBean
    private CommentReactionMapper commentReactionMapper;

    @MockBean
    private IssueSubscriberMapper issueSubscriberMapper;

    @MockBean
    private LocalOutboxEventMapper localOutboxEventMapper;

    @MockBean
    private CoreConsumedEventMapper coreConsumedEventMapper;

    @MockBean
    private RetentionPurgeMapper retentionPurgeMapper;

    @MockBean
    private org.springframework.amqp.rabbit.core.RabbitTemplate rabbitTemplate;

    @MockBean
    private RedisTemplate<String, Object> redisTemplate;

    @Test
    void contextLoads() {
    }

    @Test
    void objectStorageDefaultsMatchLocalMinio() {
        assertThat(storageProperties.getType()).isEqualTo("minio-s3");
        assertThat(storageProperties.getS3().getEndpoint()).isEqualTo("http://localhost:9000");
        assertThat(storageProperties.getS3().getAccessKey()).isEqualTo("litetask_minio");
        assertThat(storageProperties.getS3().getSecretKey()).isEqualTo("litetask_minio_password");
        assertThat(storageProperties.resolveBucket("exports")).isEqualTo("litetask-exports");
    }

    @Test
    void openApiDocsReturnsOk() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");
    }
}
