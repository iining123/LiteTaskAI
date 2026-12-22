package com.litetask.ai.testsupport;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minimal in-memory {@link VectorStore} for ai-service tests. Does NOT require a database or
 * observation registry. Supports metadata filterExpression via a tiny evaluator that handles the
 * subset {@link RagSearchService} uses (EQ + AND). Embeddings are produced by the injected
 * {@link StubEmbeddingModel}; similarity is cosine.
 *
 * <p>This deliberately implements only what the RAG code path needs; it is not a general-purpose
 * Spring AI vector store.
 */
public class InMemoryVectorStore implements VectorStore {

    private final StubEmbeddingModel embeddingModel;
    private final Map<String, StoredDoc> store = new ConcurrentHashMap<>();

    public InMemoryVectorStore(StubEmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    @Override
    public void add(List<Document> documents) {
        for (Document d : documents) {
            float[] emb = embeddingModel.embed(d);
            store.put(d.getId() == null ? UUID.randomUUID().toString() : d.getId(),
                    new StoredDoc(d, emb));
        }
    }

    @Override
    public void delete(List<String> idList) {
        if (idList != null) {
            idList.forEach(store::remove);
        }
    }

    @Override
    public void delete(Filter.Expression expression) {
        // Not used by the RAG code path.
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        float[] query = embeddingModel.embed(request.getQuery());
        List<StoredDoc> matched = new ArrayList<>();
        for (StoredDoc doc : store.values()) {
            if (request.hasFilterExpression() && !matches(request.getFilterExpression(), doc.document.getMetadata())) {
                continue;
            }
            double sim = cosine(query, doc.embedding);
            if (sim >= request.getSimilarityThreshold()) {
                matched.add(doc.withScore(sim));
            }
        }
        matched.sort(Comparator.comparingDouble((StoredDoc d) -> d.score).reversed());
        int topK = request.getTopK();
        List<Document> result = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, matched.size()); i++) {
            StoredDoc d = matched.get(i);
            Document scored = Document.builder()
                    .id(d.document.getId())
                    .text(d.document.getText())
                    .metadata(d.document.getMetadata())
                    .score(d.score)
                    .build();
            result.add(scored);
        }
        return result;
    }

    /** Test helper: clear all stored documents. */
    public void clear() {
        store.clear();
    }

    public int size() {
        return store.size();
    }

    private static boolean matches(Filter.Expression expr, Map<String, Object> metadata) {
        // Tiny evaluator: supports EQ(key,value) and AND(left,right) — the subset
        // RagSearchService builds. Unknown ops return true (permissive) since tests only use EQ/AND.
        if (expr == null) {
            return true;
        }
        Filter.ExpressionType type = expr.type();
        if (type == Filter.ExpressionType.AND) {
            return matches((Filter.Expression) expr.left(), metadata)
                    && matches((Filter.Expression) expr.right(), metadata);
        }
        if (type == Filter.ExpressionType.EQ) {
            Filter.Key key = (Filter.Key) expr.left();
            Object expected = ((Filter.Value) expr.right()).value();
            Object actual = metadata.get(key.key());
            return String.valueOf(expected).equals(String.valueOf(actual));
        }
        return true;
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private record StoredDoc(Document document, float[] embedding, double score) {
        StoredDoc(Document document, float[] embedding) {
            this(document, embedding, 0d);
        }
        StoredDoc withScore(double score) {
            return new StoredDoc(document, embedding, score);
        }
    }
}
