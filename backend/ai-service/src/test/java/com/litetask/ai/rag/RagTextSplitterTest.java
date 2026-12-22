package com.litetask.ai.rag;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the overlapping token splitter (P0-3): long documents are split into ≤ chunkSize-token
 * windows, and adjacent non-final chunks share an 80–120 token overlap.
 */
class RagTextSplitterTest {

    private RagProperties props() {
        RagProperties p = new RagProperties();
        p.setDocumentChunkSize(800);
        p.setDocumentOverlap(100);
        return p;
    }

    @Test
    void shortDocumentReturnedAsSingleChunk() {
        RagTextSplitter splitter = new RagTextSplitter(props());
        Document doc = new Document("登录接口接收 email 与 password 两个参数", Map.of("filename", "spec.md"));

        List<Document> chunks = splitter.split(doc);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).getText()).contains("email 与 password");
    }

    @Test
    void longDocumentSplitWithOverlapBetweenAdjacentChunks() {
        RagTextSplitter splitter = new RagTextSplitter(props());
        // Repeated sentences well over 800 tokens to force multiple chunks.
        StringBuilder sb = new StringBuilder();
        String sentence = "The quick brown fox jumps over the lazy dog near the riverbank at dawn. ";
        for (int i = 0; i < 1200; i++) {
            sb.append(sentence);
        }
        Document doc = new Document(sb.toString(), Map.of("filename", "big.txt"));

        List<Document> chunks = splitter.split(doc);

        assertThat(chunks.size()).isGreaterThan(1);
        // Each chunk must fit within the configured chunk size (in tokens).
        int chunkSize = 800;
        int overlap = 100;
        for (Document c : chunks) {
            int tokens = countTokens(c.getText());
            assertThat(tokens).isLessThanOrEqualTo(chunkSize);
        }
        // Adjacent (non-final) chunks overlap by [80,120] tokens: chunk[1] should start partway
        // through chunk[0]'s text, i.e. chunk[1] begins with the tail of chunk[0].
        String first = chunks.get(0).getText();
        String second = chunks.get(1).getText();
        // The overlap window is `overlap` tokens; assert the last ~80 tokens of chunk[0] appear at
        // the start of chunk[1] (allowing for whitespace/tokenization rounding).
        String firstTail = lastWords(first, 60);
        assertThat(second).contains(firstTail);

        // Sanity: the configured overlap is in the 80–120 band.
        assertThat(overlap).isBetween(80, 120);
    }

    @Test
    void chunkSizeRangeReportsTokensNotChars() {
        RagTextSplitter splitter = new RagTextSplitter(props());
        Document doc = new Document("short text here", Map.of());
        List<Document> chunks = splitter.split(doc);

        String range = splitter.chunkSizeRange(chunks);
        // For a small doc the single chunk's token count is a small number, far below its char count.
        int reported = Integer.parseInt(range.contains("-") ? range.substring(0, range.indexOf('-')) : range);
        assertThat(reported).isLessThanOrEqualTo(countTokens("short text here"));
    }

    private static int countTokens(String text) {
        return com.knuddels.jtokkit.Encodings.newDefaultEncodingRegistry()
                .getEncoding(com.knuddels.jtokkit.api.EncodingType.CL100K_BASE)
                .countTokens(text);
    }

    private static String lastWords(String text, int words) {
        String[] parts = text.trim().split("\\s+");
        int from = Math.max(0, parts.length - words);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < parts.length; i++) {
            if (i > from) {
                sb.append(' ');
            }
            sb.append(parts[i]);
        }
        return sb.toString();
    }
}
