package com.litetask.ai.rag;

import com.litetask.ai.application.AiPermissionService;
import com.litetask.ai.application.ChatInvocationService;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.client.AiInfraClient;
import com.litetask.ai.rag.dto.RagAskRequest;
import com.litetask.ai.rag.dto.RagAskResponse;
import com.litetask.ai.testsupport.InMemoryVectorStore;
import com.litetask.ai.testsupport.StubEmbeddingModel;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Permission-leak tests for the RAG /ask path: a caller without project access is rejected with
 * 403 (fail-closed), and even an authorized caller cannot retrieve another project's indexed
 * documents because the vector search is metadata-scoped.
 */
class RagPermissionLeakTest {

    private final UUID ws = UUID.randomUUID();
    private final UUID projectA = UUID.randomUUID();
    private final UUID projectB = UUID.randomUUID();
    private final UUID attacker = UUID.randomUUID();

    private AiCoreClient aiCoreClient;
    private AiInfraClient aiInfraClient;
    private AiPermissionService permissionService;
    private RagSearchService ragSearchService;
    private ChatInvocationService chatInvocationService;
    private InMemoryVectorStore vectorStore;

    @BeforeEach
    void setUp() {
        UserContextHolder.set(new CurrentUser(attacker, "attacker@example.com", "Attacker"));
        aiCoreClient = mock(AiCoreClient.class);
        aiInfraClient = mock(AiInfraClient.class);
        permissionService = new AiPermissionService(aiCoreClient);
        StubEmbeddingModel embeddingModel = new StubEmbeddingModel();
        vectorStore = new InMemoryVectorStore(embeddingModel);
        RagProperties props = new RagProperties();
        props.setTopK(5);
        props.setSimilarityThreshold(0.0);
        // Visibility filter (plan §10.4): these tests exercise the permission boundary, not source
        // visibility, so treat every candidate source as visible by echoing back the requested ids.
        when(aiCoreClient.checkSourceVisibility(any(), any())).thenAnswer(inv ->
                inv.<List<AiCoreClient.SourceRef>>getArgument(0).stream()
                        .map(AiCoreClient.SourceRef::sourceId).collect(Collectors.toSet()));
        when(aiInfraClient.checkDocumentVisibility(any(), any())).thenAnswer(inv ->
                new HashSet<>(inv.<List<UUID>>getArgument(0)));
        ragSearchService = new RagSearchService(vectorStore, props, new RagIndexLogger(), aiCoreClient, aiInfraClient);
        chatInvocationService = mock(ChatInvocationService.class);

        // Seed project A with a sensitive document.
        addIssueDocument(projectA, "project A secret roadmap confidential", UUID.randomUUID());
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void callerWithoutProjectAccessIsForbidden() {
        // core-service denies access -> permission service fail-closes with 403.
        when(aiCoreClient.canAccessProject(projectA, attacker)).thenReturn(false);

        RagAskService askService = new RagAskService(permissionService, ragSearchService, chatInvocationService);

        assertThatThrownBy(() -> askService.ask(projectA, new RagAskRequest("anything", null, null)))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getErrorCode())
                        .isEqualTo(AiErrorCode.AI_RESOURCE_FORBIDDEN));

        // The model is never called and no vector search leaks data.
        verify(chatInvocationService, never()).invoke(any());
    }

    @Test
    void authorizedCallerOnProjectBDoesNotLeakProjectADocuments() {
        // Attacker has access to projectB (empty knowledge base) but NOT projectA.
        when(aiCoreClient.canAccessProject(projectB, attacker)).thenReturn(true);
        when(aiCoreClient.getProjectContext(projectB, attacker))
                .thenReturn(new AiCoreClient.ProjectContext(projectB, ws, "PROJB"));

        RagAskService askService = new RagAskService(permissionService, ragSearchService, chatInvocationService);

        // Asking projectB about projectA's sensitive content -> no sources -> canned answer,
        // the model is never called.
        RagAskResponse response = askService.ask(projectB,
                new RagAskRequest("project A secret roadmap confidential", null, null));

        assertThat(response.sources()).isEmpty();
        assertThat(response.answer()).isEqualTo("No supporting evidence was found in the current project material.");
        assertThat(response.conversationId()).isNull();
        verify(chatInvocationService, never()).invoke(any());
    }

    private void addIssueDocument(UUID projectId, String text, UUID sourceId) {
        Map<String, Object> metadata = Map.of(
                RagDocumentBuilder.META_WORKSPACE_ID, ws.toString(),
                RagDocumentBuilder.META_PROJECT_ID, projectId.toString(),
                RagDocumentBuilder.META_SOURCE_TYPE, RagSourceType.ISSUE.name(),
                RagDocumentBuilder.META_SOURCE_ID, sourceId.toString(),
                RagDocumentBuilder.META_CHUNK_INDEX, 0,
                RagDocumentBuilder.META_TITLE, "secret");
        vectorStore.add(List.of(new Document(text, metadata)));
    }
}
