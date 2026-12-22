package com.litetask.ai.rag;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Text-vs-Tika routing in {@link RagDocumentExtractor#isPlainText}, and real DOCX extraction. */
class RagDocumentExtractorTest {

    private static final String DOCX =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    @Test
    void richContentType_usesTika_evenWhenTheNameHasNoExtension() {
        // Infra sends the document title as the name, e.g. "Project Kestrel - Mobile Launch Plan".
        assertThat(RagDocumentExtractor.isPlainText(DOCX, "Project Kestrel - Mobile Launch Plan")).isFalse();
        assertThat(RagDocumentExtractor.isPlainText("application/pdf", "Big design spec")).isFalse();
        assertThat(RagDocumentExtractor.isPlainText("application/pdf; charset=binary", "spec")).isFalse();
    }

    @Test
    void textContentTypes_areReadAsText() {
        assertThat(RagDocumentExtractor.isPlainText("text/plain", "notes")).isTrue();
        assertThat(RagDocumentExtractor.isPlainText("text/markdown", "Requirements")).isTrue();
        assertThat(RagDocumentExtractor.isPlainText("application/json", "data")).isTrue();
    }

    @Test
    void extractsTextFromARealDocx_throughTika() throws Exception {
        // Guards the commons-compress pin: an older version made POI fail with NoSuchMethodError.
        byte[] docx;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("Project Kestrel launches on 12 March 2027.");
            doc.write(out);
            docx = out.toByteArray();
        }

        List<Document> docs = new RagDocumentExtractor()
                .extract("Project Kestrel - Mobile Launch Plan", DOCX, new ByteArrayInputStream(docx));

        String text = docs.stream().map(Document::getText).reduce("", String::concat);
        assertThat(text).contains("Project Kestrel launches on 12 March 2027.");
        assertThat(text).doesNotStartWith("PK");
    }

    @Test
    void missingOrGenericContentType_fallsBackToTheExtension() {
        assertThat(RagDocumentExtractor.isPlainText(null, "plan.docx")).isFalse();
        assertThat(RagDocumentExtractor.isPlainText("application/octet-stream", "spec.pdf")).isFalse();
        assertThat(RagDocumentExtractor.isPlainText("", "readme.md")).isTrue();
        assertThat(RagDocumentExtractor.isPlainText(null, "untitled")).isTrue();
    }
}
