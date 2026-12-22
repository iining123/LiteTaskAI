package com.litetask.ai.infrastructure.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.litetask.common.web.response.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * RestClient-backed implementation of {@link AiInfraClient}. Talks to infra-service's
 * {@code /api/v1/projects/{projectId}/documents/rag-context} endpoint. Fails closed: any non-2xx,
 * timeout or deserialization error yields an empty list rather than failing the whole reindex.
 */
@Slf4j
@Configuration
public class AiInfraClientConfig {

    /**
     * Builds the production {@link AiInfraClient} backed by a {@link RestClient} pointed at
     * infra-service. Uses short connect/read timeouts (2s/5s) so a down infra-service fails a
     * document reindex closed instead of hanging it.
     *
     * @param infraServiceUrl base URL of infra-service, from {@code litetask.infra-service.url}
     *                        (defaults to {@code http://localhost:8083})
     * @return the RestClient-backed {@link AiInfraClient}
     */
    @Bean
    public AiInfraClient aiInfraClient(
            @Value("${litetask.infra-service.url:http://localhost:8083}") String infraServiceUrl) {
        RestClient restClient = RestClient.builder()
                .baseUrl(infraServiceUrl)
                .requestFactory(buildTimeoutAwareFactory())
                .build();
        return new RestClientAiInfraClient(restClient);
    }

    private static org.springframework.http.client.ClientHttpRequestFactory buildTimeoutAwareFactory() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofSeconds(2).toMillis());
        factory.setReadTimeout((int) Duration.ofSeconds(5).toMillis());
        return factory;
    }

    /**
     * RestClient-backed {@link AiInfraClient} implementation. Each request propagates the
     * calling user's id and the current trace id so infra-service can authorize and trace it.
     * Fails closed: non-2xx, timeout and deserialization errors yield an empty result so a
     * reindex skips documents rather than failing entirely.
     */
    static class RestClientAiInfraClient implements AiInfraClient {

        private final RestClient restClient;

        RestClientAiInfraClient(RestClient restClient) {
            this.restClient = restClient;
        }

        @Override
        public List<DocumentRagContext> listProjectDocumentContext(UUID projectId, UUID userId) {
            try {
                ApiResponse<List<DocumentRagContextDto>> resp = restClient.get()
                        .uri("/api/v1/projects/{projectId}/documents/rag-context", projectId)
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // Fail-closed.
                        })
                        .body(new ParameterizedTypeReference<>() {});
                if (resp == null || resp.getData() == null) {
                    return List.of();
                }
                List<DocumentRagContext> result = new ArrayList<>();
                for (DocumentRagContextDto d : resp.getData()) {
                    result.add(new DocumentRagContext(d.documentId(), d.bucket(), d.objectKey(),
                            d.filename(), d.contentType()));
                }
                return result;
            } catch (Exception ex) {
                log.warn("ai-infra listProjectDocumentContext failed for projectId={} userId={}: {}",
                        projectId, userId, ex.getClass().getSimpleName());
                return List.of();
            }
        }

        @Override
        public java.util.List<WorkspaceDocumentRagContext> listWorkspaceDocumentContext(UUID workspaceId, UUID userId) {
            try {
                ApiResponse<WorkspaceDocumentRagContextResponseDto> resp = restClient.get()
                        .uri("/internal/api/v1/rag/workspaces/{workspaceId}/documents/rag-context", workspaceId)
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // Fail-closed.
                        })
                        .body(new ParameterizedTypeReference<>() {});
                if (resp == null || resp.getData() == null || resp.getData().documents() == null) {
                    return List.of();
                }
                List<WorkspaceDocumentRagContext> result = new ArrayList<>();
                for (WorkspaceDocumentRagContextItemDto d : resp.getData().documents()) {
                    result.add(new WorkspaceDocumentRagContext(d.documentId(), d.projectId(), d.bucket(),
                            d.objectKey(), d.filename(), d.contentType()));
                }
                return result;
            } catch (Exception ex) {
                log.warn("ai-infra listWorkspaceDocumentContext failed for workspaceId={} userId={}: {}",
                        workspaceId, userId, ex.getClass().getSimpleName());
                return List.of();
            }
        }

        private static String traceId() {
            String t = MDC.get("traceId");
            return t == null ? "" : t;
        }

        @Override
        public java.util.Set<UUID> checkDocumentVisibility(List<UUID> documentIds, UUID userId) {
            if (documentIds == null || documentIds.isEmpty() || userId == null) {
                return java.util.Set.of();
            }
            try {
                ApiResponse<DocumentVisibilityResponseDto> resp = restClient.post()
                        .uri("/internal/api/v1/rag/documents/visibility")
                        .header("X-User-Id", userId.toString())
                        .header("X-Username", "ai-service")
                        .header("X-Trace-Id", traceId())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .body(new DocumentVisibilityRequestDto(documentIds))
                        .retrieve()
                        .onStatus(HttpStatusCode::isError, (req, res) -> {
                            // Fail-closed.
                        })
                        .body(new ParameterizedTypeReference<>() {});
                if (resp == null || resp.getData() == null || resp.getData().visibleDocumentIds() == null) {
                    return java.util.Set.of();
                }
                return resp.getData().visibleDocumentIds();
            } catch (Exception ex) {
                log.warn("ai-infra checkDocumentVisibility failed ({} ids): {}",
                        documentIds.size(), ex.getClass().getSimpleName());
                return java.util.Set.of();
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record DocumentRagContextDto(
            UUID documentId,
            String bucket,
            String objectKey,
            String filename,
            String contentType
    ) {
    }

    private record DocumentVisibilityRequestDto(List<UUID> documentIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record DocumentVisibilityResponseDto(java.util.Set<UUID> visibleDocumentIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record WorkspaceDocumentRagContextResponseDto(List<WorkspaceDocumentRagContextItemDto> documents) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record WorkspaceDocumentRagContextItemDto(
            UUID documentId,
            UUID projectId,
            String bucket,
            String objectKey,
            String filename,
            String contentType
    ) {
    }
}
