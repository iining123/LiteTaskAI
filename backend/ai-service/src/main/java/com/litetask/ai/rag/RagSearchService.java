package com.litetask.ai.rag;

import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.client.AiInfraClient;
import com.litetask.ai.rag.dto.RagSourceResponse;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * RAG retrieval. Uses Spring AI {@link VectorStore#similaritySearch} with a metadata
 * {@code filterExpression} that pins both {@code workspaceId} AND {@code projectId}, so a query
 * can never return another project's chunks — this is the permission boundary for RAG, enforced
 * here regardless of what the caller passed in.
 *
 * <p>There is no business-layer {@code embedding <=> ?} SQL; the filter + similarity ordering is
 * owned entirely by the PgVectorVectorStore.
 */
@Service
@RequiredArgsConstructor
public class RagSearchService {

    private final VectorStore vectorStore;
    private final RagProperties ragProperties;
    private final RagIndexLogger ragIndexLogger;
    private final AiCoreClient aiCoreClient;
    private final AiInfraClient aiInfraClient;

    /**
     * Retrieve up to {@code topK} matching {@link Document}s (with their full text) scoped to
     * {@code (workspaceId, projectId)}, most similar first; never returns documents from another
     * project. The {@link RagAskService} uses the document text to build the model context —
     * without the text the model cannot answer from the project material.
     */
    public List<Document> retrieve(UUID workspaceId, UUID projectId, String question, Integer topKOverride) {
        int topK = topKOverride != null && topKOverride > 0 ? topKOverride : ragProperties.getTopK();
        // Over-fetch (topK * 3) so the visibility filter (plan §10.4) - which drops soft-deleted
        // sources whose vectors linger while the rag.*.delete MQ event is in flight - can still
        // return up to topK visible results.
        int candidateK = topK * 3;
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        SearchRequest request = SearchRequest.builder()
                .query(question)
                .topK(candidateK)
                .similarityThreshold(ragProperties.getSimilarityThreshold())
                .filterExpression(b.and(
                        b.eq(RagDocumentBuilder.META_WORKSPACE_ID, workspaceId.toString()),
                        b.eq(RagDocumentBuilder.META_PROJECT_ID, projectId.toString())
                ).build())
                .build();

        long start = System.nanoTime();
        List<Document> docs;
        try {
            docs = vectorStore.similaritySearch(request);
        } catch (RuntimeException ex) {
            ragIndexLogger.search(currentUserId(), workspaceId, projectId, topK,
                    ragProperties.getSimilarityThreshold(), 0, (System.nanoTime() - start) / 1_000_000);
            throw ex;
        }
        long latencyMs = (System.nanoTime() - start) / 1_000_000;

        List<Document> scoped = new ArrayList<>();
        for (Document doc : docs) {
            // Defence in depth: drop any doc that does not match the requested scope, even if
            // the vector store returned it. Should never happen with the filter, but a single
            // mis-stamped row must never leak across the boundary.
            if (matchesScope(doc, workspaceId, projectId)) {
                scoped.add(doc);
            }
        }
        // Visibility filter (plan §10.4): drop candidates whose source is soft-deleted.
        List<Document> visible = filterByVisibility(scoped, topK);
        ragIndexLogger.search(currentUserId(), workspaceId, projectId, topK,
                ragProperties.getSimilarityThreshold(), visible.size(), latencyMs);
        return visible;
    }

    /**
     * Drops any candidate whose source is no longer visible (active). ISSUE/COMMENT sources are
     * batch-checked against core-service; DOCUMENT sources against infra-service. Fail-closed: if a
     * visibility call fails (returns an empty set), ALL candidates of that type are dropped - no
     * deleted content leaks into the prompt, though RAG returns fewer (or no) results while the
     * dependency is down. The parent project/workspace are NOT re-checked here: the search is already
     * scoped to an active {@code (workspaceId, projectId)} (an /ask against a deleted project fails
     * earlier), so only the source row itself (and, for a comment, its parent issue) can have gone.
     */
    private List<Document> filterByVisibility(List<Document> scoped, int topK) {
        if (scoped.isEmpty()) {
            return scoped;
        }
        UUID userId = currentUserId();
        List<AiCoreClient.SourceRef> coreSources = new ArrayList<>();
        List<UUID> documentIds = new ArrayList<>();
        for (Document doc : scoped) {
            String sourceType = str(doc.getMetadata().get(RagDocumentBuilder.META_SOURCE_TYPE));
            UUID sourceId = uuid(doc.getMetadata().get(RagDocumentBuilder.META_SOURCE_ID));
            if (sourceId == null || sourceType == null) {
                continue;
            }
            if (RagSourceType.DOCUMENT.name().equals(sourceType)) {
                documentIds.add(sourceId);
            } else {
                coreSources.add(new AiCoreClient.SourceRef(sourceType, sourceId));
            }
        }
        Set<UUID> coreVisible = coreSources.isEmpty()
                ? Set.of() : aiCoreClient.checkSourceVisibility(coreSources, userId);
        Set<UUID> docVisible = documentIds.isEmpty()
                ? Set.of() : aiInfraClient.checkDocumentVisibility(documentIds, userId);

        List<Document> result = new ArrayList<>();
        for (Document doc : scoped) {
            String sourceType = str(doc.getMetadata().get(RagDocumentBuilder.META_SOURCE_TYPE));
            UUID sourceId = uuid(doc.getMetadata().get(RagDocumentBuilder.META_SOURCE_ID));
            if (sourceId == null) {
                continue;
            }
            boolean visible = RagSourceType.DOCUMENT.name().equals(sourceType)
                    ? docVisible.contains(sourceId) : coreVisible.contains(sourceId);
            if (visible) {
                result.add(doc);
                if (result.size() >= topK) {
                    break;
                }
            }
        }
        return result;
    }

    /**
     * @return up to {@code topK} sources scoped to {@code (workspaceId, projectId)}, most
     *         similar first; never returns sources from another project.
     */
    public List<RagSourceResponse> search(UUID workspaceId, UUID projectId, String question, Integer topKOverride) {
        return retrieve(workspaceId, projectId, question, topKOverride).stream()
                .map(RagSearchService::toSource)
                .collect(Collectors.toList());
    }

    private static boolean matchesScope(Document doc, UUID workspaceId, UUID projectId) {
        Object ws = doc.getMetadata().get(RagDocumentBuilder.META_WORKSPACE_ID);
        Object proj = doc.getMetadata().get(RagDocumentBuilder.META_PROJECT_ID);
        return workspaceId.toString().equals(String.valueOf(ws))
                && projectId.toString().equals(String.valueOf(proj));
    }

    private static RagSourceResponse toSource(Document doc) {
        java.util.Map<String, Object> md = doc.getMetadata();
        String sourceType = str(md.get(RagDocumentBuilder.META_SOURCE_TYPE));
        UUID sourceId = uuid(md.get(RagDocumentBuilder.META_SOURCE_ID));
        Integer chunkIndex = intVal(md.get(RagDocumentBuilder.META_CHUNK_INDEX));
        String title = str(md.get(RagDocumentBuilder.META_TITLE));
        Double score = doc.getScore();
        return new RagSourceResponse(sourceType, sourceId, chunkIndex, title, score);
    }

    private static UUID currentUserId() {
        CurrentUser u = UserContextHolder.get();
        return u == null ? null : u.getUserId();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static UUID uuid(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return UUID.fromString(String.valueOf(o));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Integer intVal(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
