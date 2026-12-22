package com.litetask.infra.infrastructure.client;

import com.litetask.common.security.AuthHeaders;
import com.litetask.common.web.response.ApiResponse;
import com.litetask.infra.domain.permission.CorePermissionClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.UUID;

/**
 * RestClient-backed implementation of {@link CorePermissionClient}.
 * <p>
 * infra-service owns file metadata but not workspace/project/issue membership, so authorization
 * for bindings delegates to core-service's internal {@code /access} endpoints. Those endpoints
 * return a {@code boolean}, which core's {@link com.litetask.common.web.response.ApiResponseAdvice}
 * wraps in {@link ApiResponse} — i.e. {@code {"code":0,"message":"success","data":true,...}}.
 * <p>
 * We therefore deserialize into {@link ApiResponse}{@code <Boolean>} and read {@code .getData()},
 * <b>not</b> into a raw {@code Boolean}: deserializing the wrapped envelope into {@code Boolean.class}
 * silently fails, and the previous fail-closed {@code catch} swallowed the failure, returning
 * {@code false} for every call — so every attachment / document / export precheck was rejected
 * for legitimate workspace owners.
 * <p>
 * Fail-closed is preserved (any HTTP error, non-2xx, {@code null} body, or deserialization failure
 * returns {@code false} and logs at WARN), but the happy path now resolves correctly.
 */
@Component
public class CorePermissionClientImpl implements CorePermissionClient {

    private static final Logger log = LoggerFactory.getLogger(CorePermissionClientImpl.class);

    private static final ParameterizedTypeReference<ApiResponse<Boolean>> BOOLEAN_RESPONSE =
            new ParameterizedTypeReference<>() {};

    private final RestClient restClient;

    public CorePermissionClientImpl(RestClient.Builder restClientBuilder,
                                    @Value("${litetask.core-service.url}") String coreServiceUrl) {
        this.restClient = restClientBuilder.baseUrl(coreServiceUrl).build();
    }

    /**
     * Returns whether {@code userId} is a member of {@code projectId}, delegated to core-service's
     * project membership endpoint. Fail-closed (see class doc): a non-2xx response, {@code null}
     * body or deserialization failure all read as {@code false}.
     *
     * @return {@code true} only if core confirms membership
     */
    @Override
    public boolean isProjectMember(UUID projectId, UUID userId) {
        return checkAccess("/api/v1/projects/{projectId}/access", "projectId", projectId, userId);
    }

    /**
     * Returns whether {@code userId} is an admin of {@code projectId}. Same fail-closed semantics
     * as {@link #isProjectMember}.
     *
     * @return {@code true} only if core confirms project admin
     */
    @Override
    public boolean isProjectAdmin(UUID projectId, UUID userId) {
        return checkAccess("/api/v1/projects/{projectId}/admin-access", "projectId", projectId, userId);
    }

    /**
     * Returns whether {@code userId} is an admin of {@code workspaceId}. Same fail-closed semantics
     * as {@link #isProjectMember}.
     *
     * @return {@code true} only if core confirms workspace admin
     */
    @Override
    public boolean isWorkspaceAdmin(UUID workspaceId, UUID userId) {
        return checkAccess("/api/v1/workspaces/{workspaceId}/admin-access", "workspaceId", workspaceId, userId);
    }

    /**
     * Returns whether {@code userId} can access {@code issueId}. Same fail-closed semantics as
     * {@link #isProjectMember}.
     *
     * @return {@code true} only if core confirms issue access
     */
    @Override
    public boolean canAccessIssue(UUID issueId, UUID userId) {
        return checkAccess("/api/v1/issues/{issueId}/access", "issueId", issueId, userId);
    }

    /**
     * Resolves the workspace that owns {@code projectId} via core-service's internal workspace-id
     * endpoint. Unlike the boolean checks above this is not fail-closed: a non-2xx response or a
     * {@code null} body yields {@code null} (logged at WARN).
     *
     * @return the owning workspace id, or {@code null} if core could not resolve it
     */
    @Override
    public UUID getProjectWorkspaceId(UUID projectId, UUID userId) {
        try {
            ApiResponse<ProjectWorkspaceIdDto> resp = restClient.get()
                    .uri("/internal/api/v1/projects/{projectId}/workspace-id", projectId)
                    .header(AuthHeaders.USER_ID, userId.toString())
                    .header(AuthHeaders.USERNAME, "infra-service")
                    .header(AuthHeaders.TRACE_ID, currentTraceId())
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (req, res) -> { })
                    .body(PROJECT_WORKSPACE_ID_RESPONSE);
            return resp == null || resp.getData() == null ? null : resp.getData().workspaceId();
        } catch (Exception e) {
            log.warn("core-service getProjectWorkspaceId failed (projectId={} userId={}): {}",
                    projectId, userId, e.toString());
            return null;
        }
    }

    private static final ParameterizedTypeReference<ApiResponse<ProjectWorkspaceIdDto>>
            PROJECT_WORKSPACE_ID_RESPONSE = new ParameterizedTypeReference<>() {};

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private record ProjectWorkspaceIdDto(UUID workspaceId) {
    }

    private boolean checkAccess(String uriTemplate, String pathVarName, UUID pathVar, UUID userId) {
        try {
            ApiResponse<Boolean> resp = restClient.get()
                    .uri(uriTemplate, pathVar)
                    .header(AuthHeaders.USER_ID, userId.toString())
                    .header(AuthHeaders.USERNAME, "infra-service")
                    .header(AuthHeaders.TRACE_ID, currentTraceId())
                    .retrieve()
                    // Suppress the default error-response exception so HTTP 4xx/5xx fall through
                    // to a null body and a fail-closed false — core returns 403 when the user is
                    // not a member, and that must read as "no access", not a 500 to the caller.
                    .onStatus(HttpStatusCode::isError, (req, res) -> { })
                    .body(BOOLEAN_RESPONSE);
            return resp != null && Boolean.TRUE.equals(resp.getData());
        } catch (Exception e) {
            log.warn("core-service access check failed ({}={} userId={}): {}",
                    pathVarName, pathVar, userId, e.toString());
            return false;
        }
    }

    private static String currentTraceId() {
        String t = org.slf4j.MDC.get("traceId");
        return t == null ? "" : t;
    }
}
