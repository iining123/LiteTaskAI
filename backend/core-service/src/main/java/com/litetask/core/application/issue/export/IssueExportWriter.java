package com.litetask.core.application.issue.export;

import java.io.Closeable;
import java.util.List;

/**
 * Streaming writer for one export format. The application service streams batches in via
 * {@link #writeRows(List)} so the full result set is never held in memory; each batch is flushed
 * before the next is fetched.
 */
public interface IssueExportWriter extends Closeable {

    /** Writes the header row. Called exactly once before any {@link #writeRows(List)}. */
    void writeHeader();

    /** Writes a batch of enriched rows and flushes. */
    void writeRows(List<ExportIssueRow> rows);
}
