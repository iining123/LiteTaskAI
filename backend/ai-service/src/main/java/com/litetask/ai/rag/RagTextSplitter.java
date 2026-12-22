package com.litetask.ai.rag;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import com.knuddels.jtokkit.api.IntArrayList;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Project Document chunking with a real sliding-window overlap.
 *
 * <p>Spring AI 1.0.9's {@code TokenTextSplitter} has no overlap capability (its second ctor
 * argument is {@code minChunkSizeChars}, not an overlap), so chunking is reimplemented here on top
 * of jtokkit (the same CL100K_BASE tokenizer Spring AI uses). Documents are split into
 * {@code chunkSize}-token windows that advance by {@code chunkSize - overlap} tokens, so adjacent
 * chunks share {@code overlap} tokens (80–120 per the M12 plan). Issue / Comment are indexed whole
 * and never reach this splitter.
 *
 * <p>The configured chunk size / overlap come from {@link RagProperties}.
 */
@Component
@RequiredArgsConstructor
public class RagTextSplitter {

    private static final EncodingRegistry ENCODING_REGISTRY = Encodings.newDefaultEncodingRegistry();
    private static final Encoding ENCODING = ENCODING_REGISTRY.getEncoding(EncodingType.CL100K_BASE);

    private final RagProperties ragProperties;

    /**
     * Split a Project Document into overlapping {@code chunkSize}-token windows (jtokkit
     * CL100K_BASE) that advance by {@code chunkSize - overlap} tokens, so adjacent chunks share
     * {@code overlap} tokens. Each chunk keeps the original document's metadata; a document that
     * fits entirely within one window is returned unchanged (id and metadata preserved) so
     * downstream stamping keeps working.
     *
     * @param document the extracted Project Document to chunk
     * @return the chunked documents, or the single original document when it fits in one window
     */
    public List<Document> split(Document document) {
        String text = document.getText() == null ? "" : document.getText();
        IntArrayList tokens = ENCODING.encode(text);

        int chunkSize = Math.max(1, ragProperties.getDocumentChunkSize());
        int overlap = Math.max(0, Math.min(Math.max(80, Math.min(120, ragProperties.getDocumentOverlap())),
                chunkSize - 1));
        int step = Math.max(1, chunkSize - overlap);

        // Whole document fits in one chunk (or overlap disabled) — return it as-is, preserving
        // the original id/metadata so downstream stamping keeps working.
        if (tokens.size() <= chunkSize) {
            return List.of(document);
        }

        List<Document> chunks = new ArrayList<>();
        for (int start = 0; start < tokens.size(); start += step) {
            int end = Math.min(start + chunkSize, tokens.size());
            IntArrayList window = new IntArrayList();
            for (int i = start; i < end; i++) {
                window.add(tokens.get(i));
            }
            String chunkText = ENCODING.decode(window);
            chunks.add(Document.builder()
                    .text(chunkText)
                    .metadata(document.getMetadata())
                    .build());
            if (end >= tokens.size()) {
                break;
            }
        }
        return chunks;
    }

    /**
     * Helper for tests / logging: describe the chunk size range in TOKENS (not characters) without
     * leaking chunk text.
     */
    public String chunkSizeRange(List<Document> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "0";
        }
        int min = Integer.MAX_VALUE;
        int max = 0;
        for (Document d : chunks) {
            int len = d.getText() == null ? 0 : ENCODING.countTokens(d.getText());
            min = Math.min(min, len);
            max = Math.max(max, len);
        }
        return min + "-" + max;
    }
}
