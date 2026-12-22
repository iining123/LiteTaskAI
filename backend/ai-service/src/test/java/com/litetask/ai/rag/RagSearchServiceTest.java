package com.litetask.ai.rag;

import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.client.AiInfraClient;
import com.litetask.ai.rag.dto.RagSourceResponse;
import com.litetask.ai.testsupport.InMemoryVectorStore;
import com.litetask.ai.testsupport.StubEmbeddingModel;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that {@link RagSearchService} scopes results by workspaceId+projectId metadata and
 * respects topK — i.e. project A's query never returns project B's documents (the permission
 * boundary for RAG).
 */
class RagSearchServiceTest {

    private final UUID ws = UUID.randomUUID();
    private final UUID projectA = UUID.randomUUID();
    private final UUID projectB = UUID.randomUUID();

    private StubEmbeddingModel embeddingModel;
    private InMemoryVectorStore vectorStore;
    private RagSearchService ragSearchService;

    @BeforeEach
    void setUp() {
        embeddingModel = new StubEmbeddingModel();
        vectorStore = new InMemoryVectorStore(embeddingModel);
        RagProperties props = new RagProperties();
        props.setTopK(5);
        props.setSimilarityThreshold(0.0); // accept all so the scope filter is the only gate
        AiCoreClient aiCoreClient = mock(AiCoreClient.class);
        AiInfraClient aiInfraClient = mock(AiInfraClient.class);
        // Visibility filter (plan §10.4): these tests exercise scope, not visibility, so treat every
        // candidate source as visible by echoing back the requested ids.
        when(aiCoreClient.checkSourceVisibility(any(), any())).thenAnswer(inv ->
                inv.<List<AiCoreClient.SourceRef>>getArgument(0).stream()
                        .map(AiCoreClient.SourceRef::sourceId).collect(Collectors.toSet()));
        when(aiInfraClient.checkDocumentVisibility(any(), any())).thenAnswer(inv ->
                new HashSet<>(inv.<List<UUID>>getArgument(0)));
        ragSearchService = new RagSearchService(vectorStore, props, new RagIndexLogger(), aiCoreClient, aiInfraClient);
        // RagSearchService reads the current user only for the search log; supply one.
        UserContextHolder.set(new CurrentUser(UUID.randomUUID(), "tester", null));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void searchReturnsOnlyTheRequestedProject() {
        addDocument(projectA, "登录接口入参 email password", "login");
        addDocument(projectB, "登录接口入参 email password", "login-duplicate");

        List<RagSourceResponse> aResults = ragSearchService.search(ws, projectA, "登录接口入参", null);
        List<RagSourceResponse> bResults = ragSearchService.search(ws, projectB, "登录接口入参", null);

        assertThat(aResults).hasSize(1);
        // The returned source must belong to projectA — proving projectB's doc did not leak.
        assertThat(aResults.get(0).title()).isEqualTo("login");
        assertThat(bResults).hasSize(1);
        assertThat(bResults.get(0).title()).isEqualTo("login-duplicate");
    }

    @Test
    void topKTruncatesResults() {
        addDocument(projectA, "alpha bravo charlie", "s1");
        addDocument(projectA, "alpha bravo delta", "s2");
        addDocument(projectA, "alpha bravo echo", "s3");

        List<RagSourceResponse> results = ragSearchService.search(ws, projectA, "alpha bravo", 2);
        assertThat(results).hasSize(2);
    }

    @Test
    void forgedProjectIdCannotLeakAnotherProjectsData() {
        addDocument(projectA, "secret project A roadmap details", "secret-a");
        // Attacker queries projectB (which has nothing indexed) but hopes to leak projectA's doc.
        List<RagSourceResponse> results = ragSearchService.search(ws, projectB, "secret project A roadmap details", null);
        assertThat(results).isEmpty();
    }

    private void addDocument(UUID projectId, String text, String idSuffix) {
        UUID sourceId = UUID.nameUUIDFromBytes(idSuffix.getBytes());
        Map<String, Object> metadata = Map.of(
                RagDocumentBuilder.META_WORKSPACE_ID, ws.toString(),
                RagDocumentBuilder.META_PROJECT_ID, projectId.toString(),
                RagDocumentBuilder.META_SOURCE_TYPE, RagSourceType.ISSUE.name(),
                RagDocumentBuilder.META_SOURCE_ID, sourceId.toString(),
                RagDocumentBuilder.META_CHUNK_INDEX, 0,
                RagDocumentBuilder.META_TITLE, idSuffix);
        vectorStore.add(List.of(new Document(text, metadata)));
    }
}
