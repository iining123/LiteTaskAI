package com.litetask.ai.testsupport;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.Embedding;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic in-memory {@link EmbeddingModel} for ai-service tests. Generates a stable
 * 768-dim float vector per text so an {@link org.springframework.ai.vectorstore.VectorStore}
 * can compute similarity without a real provider.
 *
 * <p>The vector is seeded from the text's characters: dimension i is the average of character
 * codes that map to i modulo the text length. Deterministic, cheap, and good enough to make
 * identical / similar texts score higher than unrelated ones in a cosine similarity store.
 */
public class StubEmbeddingModel implements EmbeddingModel {

    public static final int DIMENSIONS = 768;

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<Embedding> embeddings = new ArrayList<>();
        int index = 0;
        for (String text : request.getInstructions()) {
            embeddings.add(new Embedding(embed(text), index++));
        }
        return new EmbeddingResponse(embeddings);
    }

    @Override
    public float[] embed(Document document) {
        return embed(document.getText());
    }

    @Override
    public float[] embed(String text) {
        return vectorFor(text);
    }

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }

    private static float[] vectorFor(String text) {
        float[] v = new float[DIMENSIONS];
        if (text == null || text.isEmpty()) {
            return v;
        }
        int len = text.length();
        float[] sums = new float[DIMENSIONS];
        int[] counts = new int[DIMENSIONS];
        for (int i = 0; i < len; i++) {
            int dim = i % DIMENSIONS;
            sums[dim] += text.charAt(i);
            counts[dim]++;
        }
        for (int i = 0; i < DIMENSIONS; i++) {
            v[i] = counts[i] == 0 ? 0f : sums[i] / counts[i] / 128f; // normalize to ~[-2,2]
        }
        return v;
    }
}
