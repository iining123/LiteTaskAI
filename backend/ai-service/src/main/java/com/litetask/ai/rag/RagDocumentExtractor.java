package com.litetask.ai.rag;

import com.litetask.ai.domain.AiErrorCode;
import com.litetask.common.core.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Extracts plain text from a Project Document byte stream using the Spring AI Document Pipeline.
 *
 * <p>Text / Markdown are read directly via {@link TextReader}; PDF / DOCX / other rich formats
 * go through {@link TikaDocumentReader} (Apache Tika). Unsupported / un-extractable content
 * surfaces as {@link AiErrorCode#AI_RAG_UNSUPPORTED_DOCUMENT} /
 * {@link AiErrorCode#AI_RAG_EXTRACTION_FAILED}.
 */
@Slf4j
@Component
public class RagDocumentExtractor {

    /**
     * Extract plain-text {@link Document}s from a Project Document byte stream. Text/Markdown are
     * read directly via {@link TextReader}; PDF/DOCX and other rich formats go through
     * {@link TikaDocumentReader}. An empty extraction result and any unexpected failure surface as
     * a {@link BizException} with {@link AiErrorCode#AI_RAG_EXTRACTION_FAILED}.
     *
     * @return the extracted document(s); never empty
     */
    public List<Document> extract(String filename, String contentType, InputStream content) {
        byte[] bytes = readAll(content);
        Resource resource = new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename == null ? "rag-document" : filename;
            }
        };
        try {
            if (isPlainText(contentType, filename)) {
                TextReader reader = new TextReader(resource);
                reader.setCharset(java.nio.charset.StandardCharsets.UTF_8);
                List<Document> docs = reader.get();
                if (docs.isEmpty()) {
                    throw new BizException(AiErrorCode.AI_RAG_EXTRACTION_FAILED, "Empty document text");
                }
                return docs;
            }
            // Rich formats (pdf, docx, ...) — let Tika handle extraction.
            TikaDocumentReader reader = new TikaDocumentReader(resource);
            List<Document> docs = reader.get();
            if (docs.isEmpty()) {
                throw new BizException(AiErrorCode.AI_RAG_EXTRACTION_FAILED, "Tika returned no text");
            }
            return docs;
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("RAG document extraction failed filename={} contentType={}: {}",
                    filename, contentType, ex.getClass().getSimpleName());
            throw new BizException(AiErrorCode.AI_RAG_EXTRACTION_FAILED, "Document extraction failed");
        }
    }

    /**
     * Whether to read the bytes as UTF-8 text rather than through Tika. A specific content type
     * decides; the file extension is only a fallback when the type is missing or generic. The
     * "filename" is often the document title, which has no extension, so checking it first sent
     * PDF and DOCX bytes to the text reader (raw zip/PDF bytes as chunks, and a NUL byte that
     * PostgreSQL rejects).
     */
    static boolean isPlainText(String contentType, String filename) {
        String ct = contentType == null ? "" : contentType.toLowerCase().split(";")[0].trim();
        if (ct.startsWith("text/") || ct.contains("markdown") || ct.contains("json") || ct.contains("csv")) {
            return true;
        }
        if (!ct.isEmpty() && !"application/octet-stream".equals(ct)) {
            return false; // a specific binary type such as application/pdf: let Tika handle it
        }
        String name = filename == null ? "" : filename.toLowerCase();
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return true; // no extension -> assume plain text
        }
        String ext = name.substring(dot + 1);
        return switch (ext) {
            case "txt", "md", "markdown", "csv", "json", "log", "xml", "yaml", "yml" -> true;
            default -> false;
        };
    }

    private static byte[] readAll(InputStream in) {
        try (InputStream is = in;
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            is.transferTo(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new BizException(AiErrorCode.AI_RAG_EXTRACTION_FAILED, "Failed to read document stream");
        }
    }
}
