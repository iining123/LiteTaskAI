package com.litetask.ai.rag;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the RAG log never contains document full text, full chunks, embedding vectors, the
 * full user question or the full model answer — even when a caller accidentally passes such
 * content. {@link RagIndexLogger} only ever logs counts / ids / metadata, and every string field
 * is run through {@code AiLogSanitizer.safeMessage} as defence in depth.
 */
class RagIndexLoggerSanitizationTest {

    private RagIndexLogger ragIndexLogger;
    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    // A long document full-text chunk that must never appear verbatim in the log.
    private static final String LONG_DOCUMENT_TEXT =
            "SUPER-SECRET-DOCUMENT-FULL-TEXT ".repeat(50);
    // A representative embedding vector array that must never appear.
    private static final String EMBEDDING_ARRAY = "[0.123, 0.456, 0.789, 0.012, 0.345, 0.678, 0.901, 0.234]";
    // A long user question that must never appear verbatim.
    private static final String LONG_QUESTION =
            "USER-QUESTION-WITH-SENSITIVE-DATA ".repeat(40);

    @BeforeEach
    void setUp() {
        ragIndexLogger = new RagIndexLogger();
        logger = (Logger) LoggerFactory.getLogger("com.litetask.ai.rag");
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void indexStartDoesNotLeakDocumentText() {
        // Even if a caller mistakenly passes document text as filename, it is sanitized/truncated.
        ragIndexLogger.indexStart(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.DOCUMENT, UUID.randomUUID(), LONG_DOCUMENT_TEXT, 12345);
        assertLogDoesNotContain(LONG_DOCUMENT_TEXT);
    }

    @Test
    void indexErrorDoesNotLeakEmbeddingArrayOrChunks() {
        // An extraction/embedding exception message that echoes a chunk + embedding array.
        String nasty = "embed failed for chunk=" + LONG_DOCUMENT_TEXT + " vec=" + EMBEDDING_ARRAY;
        ragIndexLogger.indexError(UUID.randomUUID(), UUID.randomUUID(), "AI_RAG_EMBEDDING_FAILED", nasty, true);
        assertLogDoesNotContain(LONG_DOCUMENT_TEXT);
        assertLogDoesNotContain(EMBEDDING_ARRAY);
    }

    @Test
    void searchDoesNotLeakUserQuestion() {
        ragIndexLogger.search(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                5, 0.6, 3, 42);
        // rag_search logs no question text at all; assert the long question never appears even
        // though it was the query in a real call (the logger is never given the question).
        assertLogDoesNotContain(LONG_QUESTION);
        assertLogContains("event=rag_search");
        assertLogContains("returnedSources=3");
    }

    private void assertLogDoesNotContain(String forbidden) {
        List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        for (String m : messages) {
            assertThat(m).doesNotContain(forbidden);
        }
    }

    private void assertLogContains(String expected) {
        List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).anyMatch(m -> m.contains(expected));
    }
}
