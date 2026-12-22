package com.litetask.infra.infrastructure.client;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestToUriTemplate;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest;

/**
 * Exercises {@link CorePermissionClientImpl} against a mocked HTTP transport rather than mocking
 * the {@link com.litetask.infra.domain.permission.CorePermissionClient} interface itself.
 * <p>
 * The previous regression — every permission check returning {@code false} for legitimate owners —
 * was invisible precisely because every other test mocked the interface at the caller side. These
 * tests deserialize the <b>real</b> {@code ApiResponse<Boolean>} envelope core returns
 * ({@code {"code":0,"message":"success","data":true}}), so a regression to {@code .body(Boolean.class)}
 * would turn {@link #isProjectMemberReturnsTrueForWrappedEnvelope} red.
 */
class CorePermissionClientImplTest {

    private static final String BASE = "http://core.test";

    private CorePermissionClientImpl newClient(RestClient.Builder builder) {
        return new CorePermissionClientImpl(builder, BASE);
    }

    @Test
    void isProjectMemberReturnsTrueForWrappedEnvelope() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        server.expect(requestToUriTemplate(BASE + "/api/v1/projects/{projectId}/access", projectId))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-User-Id", userId.toString()))
                .andRespond(withSuccess(
                        "{\"code\":0,\"message\":\"success\",\"data\":true,\"traceId\":\"t1\"}",
                        MediaType.APPLICATION_JSON));

        boolean member = newClient(builder).isProjectMember(projectId, userId);

        assertThat(member).isTrue();
        server.verify();
    }

    @Test
    void isProjectMemberReturnsFalseWhenCoreReturnsDataFalse() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        server.expect(requestToUriTemplate(BASE + "/api/v1/projects/{projectId}/access", projectId))
                .andRespond(withSuccess(
                        "{\"code\":0,\"message\":\"success\",\"data\":false,\"traceId\":\"t2\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(newClient(builder).isProjectMember(projectId, userId)).isFalse();
        server.verify();
    }

    @Test
    void isProjectMemberFailsClosedOnHttpError() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // core returns 401 when the internal caller is not recognized — must read as "no access".
        server.expect(requestToUriTemplate(BASE + "/api/v1/projects/{projectId}/access", projectId))
                .andRespond(withUnauthorizedRequest());

        assertThat(newClient(builder).isProjectMember(projectId, userId)).isFalse();
        server.verify();
    }

    @Test
    void isProjectMemberFailsClosedOnNonEnvelopeBody() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // A bare boolean body (the old wrong assumption) or any non-envelope payload must not
        // throw — it must degrade to fail-closed false.
        server.expect(requestToUriTemplate(BASE + "/api/v1/projects/{projectId}/access", projectId))
                .andRespond(withSuccess("true", MediaType.TEXT_PLAIN));

        assertThat(newClient(builder).isProjectMember(projectId, userId)).isFalse();
        server.verify();
    }

    @Test
    void canAccessIssueReturnsTrueForWrappedEnvelope() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID issueId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        server.expect(requestToUriTemplate(BASE + "/api/v1/issues/{issueId}/access", issueId))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-User-Id", userId.toString()))
                .andRespond(withSuccess(
                        "{\"code\":0,\"message\":\"success\",\"data\":true,\"traceId\":\"t3\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(newClient(builder).canAccessIssue(issueId, userId)).isTrue();
        server.verify();
    }

    @Test
    void getProjectWorkspaceIdReturnsUuidFromWrappedEnvelope() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        server.expect(requestToUriTemplate(BASE + "/internal/api/v1/projects/{projectId}/workspace-id", projectId))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-User-Id", userId.toString()))
                .andRespond(withSuccess(
                        "{\"code\":0,\"message\":\"success\",\"data\":{\"workspaceId\":\"" + workspaceId + "\"},\"traceId\":\"t\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(newClient(builder).getProjectWorkspaceId(projectId, userId)).isEqualTo(workspaceId);
        server.verify();
    }

    @Test
    void getProjectWorkspaceIdFailsClosedOnHttpError() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        server.expect(requestToUriTemplate(BASE + "/internal/api/v1/projects/{projectId}/workspace-id", projectId))
                .andRespond(withUnauthorizedRequest());

        assertThat(newClient(builder).getProjectWorkspaceId(projectId, userId)).isNull();
        server.verify();
    }
}
