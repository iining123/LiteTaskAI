package com.litetask.ai.infrastructure.client;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AiCoreClientConfigTest {

    @Test
    void workspaceReindexContextHttpFailureIsRetryableException() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://core.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AiCoreClient client = new AiCoreClientConfig.RestClientAiCoreClient(builder.build());
        UUID workspaceId = UUID.randomUUID();
        server.expect(once(), requestTo("http://core.test/internal/api/v1/rag/workspaces/"
                        + workspaceId + "/reindex-context"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> client.getWorkspaceReindexContext(workspaceId, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unavailable");
        server.verify();
    }

    @Test
    void validEmptyWorkspaceIsDistinctFromTransportFailure() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://core.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AiCoreClient client = new AiCoreClientConfig.RestClientAiCoreClient(builder.build());
        UUID workspaceId = UUID.randomUUID();
        server.expect(once(), requestTo("http://core.test/internal/api/v1/rag/workspaces/"
                        + workspaceId + "/reindex-context"))
                .andRespond(withSuccess("{\"code\":0,\"message\":\"ok\",\"data\":{\"projects\":[]}}",
                        MediaType.APPLICATION_JSON));

        AiCoreClient.WorkspaceReindexContext result =
                client.getWorkspaceReindexContext(workspaceId, UUID.randomUUID());

        assertThat(result).isNotNull();
        assertThat(result.projects()).isEmpty();
        server.verify();
    }
}
