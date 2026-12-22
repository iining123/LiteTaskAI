package com.litetask.ai.infrastructure.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.litetask.common.web.response.ApiResponse;
import com.litetask.common.web.response.PageResult;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * RestClient-backed implementation of {@link AiCoreClient}.
 * <p>
 * Talks to core-service over its {@code /api/v1/.../access} and {@code /api/v1/issues/{id}}
 * endpoints. Always propagates the calling user id and the current trace id so
 * core-service can authorize the request as if it came from the original user.
 * <p>
 * Fails closed: any non-2xx, timeout or deserialization error is treated as
 * "no access" / "no context" rather than letting the AI operation proceed.
 */
@Slf4j
@Configuration
public class AiCoreClientConfig {

    /**
     * Builds the production {@link AiCoreClient} backed by a {@link RestClient} pointed at
     * core-service. Uses short connect/read timeouts (2s/5s) so a slow or down core-service
     * fails the call closed rather than hanging an AI request.
     *
     * @param coreServiceUrl base URL of core-service, from {@code litetask.core-service.url}
     *                       (defaults to {@code http://localhost:8082})
     * @return the RestClient-backed {@link AiCoreClient}
     */
    @Bean
    public AiCoreClient aiCoreClient(@Value("${litetask.core-service.url:http://localhost:8082}") String coreServiceUrl) {
        RestClient restClient = RestClient.builder()
                .baseUrl(coreServiceUrl)
                .requestFactory(buildTimeoutAwareFactory())
                .build();
        return new RestClientAiCoreClient(restClient);
    }

    private static org.springframework.http.client.ClientHttpRequestFactory buildTimeoutAwareFactory() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofSeconds(2).toMillis());
        factory.setReadTimeout((int) Duration.ofSeconds(5).toMillis());
        return factory;
    }

    /**
     * RestClient-backed {@link AiCoreClient} implementation. Every request propagates the
     * calling user's id ({@code X-User-Id}), the service identity ({@code X-Username}) and the
     * current trace id ({@code X-Trace-Id}) so core-service authorizes and traces the call as
     * if the original user made it. All methods fail closed: non-2xx responses, timeouts and
     * deserialization errors are surfaced as {@code false}/{@code null}/empty results rather
     * than letting an AI operation proceed on unchecked access.
     */
    static class RestClientAiCoreClient implements AiCoreClient {

        private final RestClient restClient;

        RestClientAiCoreClient(RestClient restClient) {
            this.restClient = restClient;
        }

        @Override
        public boolean canAccessProject(UUID projectId, UUID userId) {
            return getBoolean("/api/v1/projects/{projectId}/access", projectId, userId);
        }

        @Override
        public boolean canAccessIssue(UUID issueId, UUID userId) {
            return getBoolean("/api/v1/issues/{issueId}/access", issueId, userId);
        }

        @Override
        public IssueContext getIssueContext(UUID issueId, UUID userId) {
            IssueRagContext rc = getIssueRagContext(issueId, userId);
            if (rc == null) {
                return null;
            }
            return new IssueContext(
                    rc.issueId(),
                    rc.projectId(),
                    rc.workspaceId(),
                    rc.title(),
                    rc.description(),
                    rc.stateName(),
                    rc.priority()
            );
        }

        @Override
        public IssueRagContext getIssueRagContext(UUID issueId, UUID userId) {
            IssueDetailDto d = getIssue(issueId, userId);
            if (d == null) {
                return null;
            }
            List<String> assigneeNames = d.assignees() == null ? List.of()
                    : d.assignees().stream().map(IssueDetailDto.AssigneeDto::displayName).toList();
            List<String> labelNames = d.labels() == null ? List.of()
                    : d.labels().stream().map(IssueDetailDto.LabelDto::name).toList();
            return new IssueRagContext(
                    d.id(),
                    d.workspaceId(),
                    d.projectId(),
                    null,
                    d.number(),
                    d.issueKey(),
                    d.title(),
                    d.description(),
                    d.state() == null ? null : d.state().name(),
                    d.priority(),
                    assigneeNames,
                    labelNames
            );
        }

        @Override
        public CommentRagContext getCommentRagContext(UUID commentId, UUID issueId, UUID userId) {
            IssueDetailDto issue = getIssue(issueId, userId);
            if (issue == null) {
                return null;
            }
            // No single-comment endpoint; page through the issue's comments and match by id.
            CommentDto target = null;
            for (int page = 1; page <= 20; page++) {
                ApiResponse<PageResult<CommentDto>> resp = getComments(issueId, userId, page, 200);
                if (resp == null || resp.getData() == null
                        || resp.getData().getItems() == null || resp.getData().getItems().isEmpty()) {
                    break;
                }
                for (CommentDto c : resp.getData().getItems()) {
                    if (commentId.equals(c.id())) {
                        target = c;
                        break;
                    }
                }
                if (target != null || !resp.getData().isHasNext()) {
                    break;
                }
            }
            if (target == null) {
                log.warn("ai-core comment not found within issue comments: commentId={} issueId={}", commentId, issueId);
                return null;
            }
            String authorName = target.author() == null ? null : target.author().displayName();
            return new CommentRagContext(
                    target.id(),
                    issueId,
                    issue.workspaceId(),
                    issue.projectId(),
                    issue.issueKey(),
                    issue.title(),
                    authorName,
                    target.content(),
                    target.createdAt()
            );
        }

        @Override
        public ProjectContext getProjectContext(UUID projectId, UUID userId) {
            try {
                ApiResponse<ProjectDetailDto> resp = restClient.get()
                        .uri("/api/v1/projects/{projectId}", projectId)
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // Fail-closed; surface as "not found / no access".
                        })
                        .body(new org.springframework.core.ParameterizedTypeReference<>() {});
                if (resp == null || resp.getData() == null) {
                    return null;
                }
                ProjectDetailDto p = resp.getData();
                return new ProjectContext(p.id(), p.workspaceId(), p.identifier());
            } catch (Exception ex) {
                log.warn("ai-core getProjectContext failed for projectId={} userId={}: {}",
                        projectId, userId, ex.getClass().getSimpleName());
                return null;
            }
        }

        @Override
        public List<UUID> listProjectIssueIds(UUID projectId, UUID userId) {
            List<UUID> ids = new ArrayList<>();
            for (int page = 1; page <= 50; page++) {
                ApiResponse<PageResult<IssueListItemDto>> resp;
                try {
                    final int pageNo = page;
                    resp = restClient.get()
                            .uri(builder -> builder.path("/api/v1/projects/{projectId}/issues")
                                    .queryParam("page", pageNo)
                                    .queryParam("size", 200)
                                    .build(projectId))
                            .header("X-User-Id", userId.toString())
                            .header("X-Username", "ai-service")
                            .header("X-Trace-Id", traceId())
                            .retrieve()
                            .onStatus(HttpStatusCode::isError, (req, res) -> {
                                // Fail-closed.
                            })
                            .body(new org.springframework.core.ParameterizedTypeReference<>() {});
                } catch (Exception ex) {
                    log.warn("ai-core listProjectIssueIds failed for projectId={} userId={} page={}: {}",
                            projectId, userId, page, ex.getClass().getSimpleName());
                    return List.of();
                }
                if (resp == null || resp.getData() == null
                        || resp.getData().getItems() == null || resp.getData().getItems().isEmpty()) {
                    break;
                }
                for (IssueListItemDto item : resp.getData().getItems()) {
                    if (item.id() != null) {
                        ids.add(item.id());
                    }
                }
                if (!resp.getData().isHasNext()) {
                    break;
                }
            }
            return ids;
        }

        @Override
        public List<UUID> listWorkspaceProjectIds(UUID workspaceId, UUID userId) {
            List<UUID> ids = new ArrayList<>();
            for (int page = 1; page <= 50; page++) {
                ApiResponse<PageResult<ProjectListItemDto>> resp;
                try {
                    final int pageNo = page;
                    resp = restClient.get()
                            .uri(builder -> builder.path("/api/v1/workspaces/{workspaceId}/projects")
                                    .queryParam("page", pageNo)
                                    .queryParam("size", 200)
                                    .build(workspaceId))
                            .header("X-User-Id", userId.toString())
                            .header("X-Username", "ai-service")
                            .header("X-Trace-Id", traceId())
                            .retrieve()
                            .onStatus(HttpStatusCode::isError, (req, res) -> {
                                // Fail-closed.
                            })
                            .body(new org.springframework.core.ParameterizedTypeReference<>() {});
                } catch (Exception ex) {
                    log.warn("ai-core listWorkspaceProjectIds failed for workspaceId={} userId={} page={}: {}",
                            workspaceId, userId, page, ex.getClass().getSimpleName());
                    return List.of();
                }
                if (resp == null || resp.getData() == null
                        || resp.getData().getItems() == null || resp.getData().getItems().isEmpty()) {
                    break;
                }
                for (ProjectListItemDto item : resp.getData().getItems()) {
                    if (item.id() != null) {
                        ids.add(item.id());
                    }
                }
                if (!resp.getData().isHasNext()) {
                    break;
                }
            }
            return ids;
        }

        @Override
        public WorkspaceReindexContext getWorkspaceReindexContext(UUID workspaceId, UUID userId) {
            try {
                ApiResponse<WorkspaceReindexContextDto> resp = restClient.get()
                        .uri("/internal/api/v1/rag/workspaces/{workspaceId}/reindex-context", workspaceId)
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            throw new IllegalStateException("core-service workspace reindex context HTTP "
                                    + res.getStatusCode().value());
                        })
                        .body(new org.springframework.core.ParameterizedTypeReference<>() {});
                if (resp == null || resp.getData() == null || resp.getData().projects() == null) {
                    throw new IllegalStateException("core-service returned an incomplete workspace reindex context");
                }
                List<ProjectReindexContext> projects = resp.getData().projects().stream().map(p ->
                        new ProjectReindexContext(
                                p.projectId(),
                                p.workspaceId(),
                                p.identifier(),
                                p.issues() == null ? List.of() : p.issues().stream()
                                        .map(i -> new AiCoreClient.IssueRagContext(
                                                i.issueId(), i.workspaceId(), i.projectId(), i.identifier(),
                                                i.number(), i.issueKey(), i.title(), i.description(),
                                                i.stateName(), i.priority(),
                                                i.assigneeNames() == null ? List.of() : i.assigneeNames(),
                                                i.labelNames() == null ? List.of() : i.labelNames()))
                                        .toList(),
                                p.comments() == null ? List.of() : p.comments().stream()
                                        .map(c -> new AiCoreClient.CommentRagContext(
                                                c.commentId(), c.issueId(), c.workspaceId(), c.projectId(),
                                                c.issueKey(), c.issueTitle(), c.authorName(), c.content(),
                                                c.createdAt()))
                                        .toList()
                        )).toList();
                return new WorkspaceReindexContext(projects);
            } catch (Exception ex) {
                log.warn("ai-core getWorkspaceReindexContext failed for workspaceId={} userId={}: {}",
                        workspaceId, userId, ex.getClass().getSimpleName());
                throw new IllegalStateException("core-service workspace reindex context unavailable", ex);
            }
        }

        @Override
        public java.util.Set<UUID> checkSourceVisibility(List<AiCoreClient.SourceRef> sources, UUID userId) {
            if (sources == null || sources.isEmpty() || userId == null) {
                return java.util.Set.of();
            }
            try {
                ApiResponse<VisibilityResponseDto> resp = restClient.post()
                        .uri("/internal/api/v1/rag/sources/visibility")
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .body(new VisibilityRequestDto(sources))
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // Fail-closed.
                        })
                        .body(new org.springframework.core.ParameterizedTypeReference<>() {});
                if (resp == null || resp.getData() == null || resp.getData().visibleSourceIds() == null) {
                    return java.util.Set.of();
                }
                return resp.getData().visibleSourceIds();
            } catch (Exception ex) {
                log.warn("ai-core checkSourceVisibility failed for userId={} ({} sources): {}",
                        userId, sources.size(), ex.getClass().getSimpleName());
                return java.util.Set.of();
            }
        }

        private IssueDetailDto getIssue(UUID issueId, UUID userId) {
            try {
                ApiResponse<IssueDetailDto> resp = restClient.get()
                        .uri("/api/v1/issues/{issueId}", issueId)
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // Fail-closed; do not throw because we want to surface a single
                            // domain-level "forbidden" / "not-found" upstream.
                        })
                        .body(new org.springframework.core.ParameterizedTypeReference<>() {});
                return resp == null ? null : resp.getData();
            } catch (Exception ex) {
                log.warn("ai-core getIssue failed for issueId={} userId={}: {}",
                        issueId, userId, ex.getClass().getSimpleName());
                return null;
            }
        }

        private ApiResponse<PageResult<CommentDto>> getComments(UUID issueId, UUID userId, int page, int size) {
            try {
                return restClient.get()
                        .uri(builder -> builder.path("/api/v1/issues/{issueId}/comments")
                                .queryParam("page", page)
                                .queryParam("size", size)
                                .build(issueId))
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // Fail-closed.
                        })
                        .body(new org.springframework.core.ParameterizedTypeReference<>() {});
            } catch (Exception ex) {
                log.warn("ai-core getComments failed for issueId={} userId={} page={}: {}",
                        issueId, userId, page, ex.getClass().getSimpleName());
                return null;
            }
        }

        @Override
        public List<CommentRef> listProjectCommentRefs(UUID projectId, UUID userId) {
            List<CommentRef> refs = new ArrayList<>();
            List<UUID> issueIds = listProjectIssueIds(projectId, userId);
            for (UUID issueId : issueIds) {
                for (int page = 1; page <= 50; page++) {
                    ApiResponse<PageResult<CommentDto>> resp;
                    try {
                        resp = getComments(issueId, userId, page, 200);
                    } catch (Exception ex) {
                        log.warn("ai-core listProjectCommentRefs failed for issueId={} page={}: {}",
                                issueId, page, ex.getClass().getSimpleName());
                        break;
                    }
                    if (resp == null || resp.getData() == null
                            || resp.getData().getItems() == null || resp.getData().getItems().isEmpty()) {
                        break;
                    }
                    for (CommentDto c : resp.getData().getItems()) {
                        if (c.id() != null) {
                            refs.add(new CommentRef(c.id(), issueId));
                        }
                    }
                    if (!resp.getData().isHasNext()) {
                        break;
                    }
                }
            }
            return refs;
        }

        private boolean getBoolean(String uriTemplate, UUID resourceId, UUID userId) {
            try {
                ApiResponse<Boolean> resp = restClient.get()
                        .uri(uriTemplate, resourceId)
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // swallow; fall through with a null body.
                        })
                        .body(new org.springframework.core.ParameterizedTypeReference<>() {});
                return resp != null && Boolean.TRUE.equals(resp.getData());
            } catch (Exception ex) {
                log.warn("ai-core access check failed for {} resourceId={} userId={}: {}",
                        uriTemplate, resourceId, userId, ex.getClass().getSimpleName());
                return false;
            }
        }

        private static String traceId() {
            String t = MDC.get("traceId");
            return t == null ? "" : t;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record IssueDetailDto(
            UUID id,
            UUID workspaceId,
            UUID projectId,
            Integer number,
            String issueKey,
            String title,
            String description,
            String priority,
            StateDto state,
            List<AssigneeDto> assignees,
            List<LabelDto> labels
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record StateDto(UUID id, String name) {
        }
        @JsonIgnoreProperties(ignoreUnknown = true)
        record AssigneeDto(UUID userId, String displayName, String avatarUrl) {
        }
        @JsonIgnoreProperties(ignoreUnknown = true)
        record LabelDto(UUID id, String name) {
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CommentDto(
            UUID id,
            UUID issueId,
            AuthorDto author,
            String content,
            java.time.LocalDateTime createdAt
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record AuthorDto(UUID userId, String displayName) {
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProjectDetailDto(
            UUID id,
            UUID workspaceId,
            String identifier
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record IssueListItemDto(UUID id) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProjectListItemDto(UUID id) {
    }

    private record VisibilityRequestDto(List<AiCoreClient.SourceRef> sources) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record VisibilityResponseDto(java.util.Set<UUID> visibleSourceIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record WorkspaceReindexContextDto(List<ProjectReindexContextDto> projects) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProjectReindexContextDto(
            UUID projectId,
            UUID workspaceId,
            String identifier,
            List<IssueRagContextDto> issues,
            List<CommentRagContextDto> comments
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record IssueRagContextDto(
            UUID issueId,
            UUID workspaceId,
            UUID projectId,
            String identifier,
            Integer number,
            String issueKey,
            String title,
            String description,
            String stateName,
            String priority,
            List<String> assigneeNames,
            List<String> labelNames
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CommentRagContextDto(
            UUID commentId,
            UUID issueId,
            UUID workspaceId,
            UUID projectId,
            String issueKey,
            String issueTitle,
            String authorName,
            String content,
            java.time.LocalDateTime createdAt
    ) {
    }
}
