package com.litetask.core.application.issue.export;

import lombok.extern.slf4j.Slf4j;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Streaming RFC-4180 CSV writer. Wraps a {@link BufferedWriter} over the given {@link OutputStream}
 * and writes one batch at a time, flushing after each batch so the process never holds the full
 * export in memory. Fields containing the separator, quote, or a newline are quoted and embedded
 * quotes are doubled, per the RFC.
 */
@Slf4j
public class IssueCsvWriter implements IssueExportWriter {

    private static final char SEPARATOR = ',';
    private static final char QUOTE = '"';
    private static final String LINE_END = "\r\n";

    private final BufferedWriter out;
    private final String identifierPrefix;

    /**
     * Creates a streaming RFC-4180 CSV writer over {@code outputStream} encoded in UTF-8.
     * {@code identifierPrefix} (the project's identifier) is prepended to each issue number to compose
     * its human-readable key; a blank/null prefix falls back to {@code ISSUE}.
     *
     * @param outputStream      target for the CSV bytes; closed by {@link #close()}
     * @param identifierPrefix  project identifier used to compose issue keys
     */
    public IssueCsvWriter(OutputStream outputStream, String identifierPrefix) {
        this.identifierPrefix = identifierPrefix;
        this.out = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8));
    }

    @Override
    public void writeHeader() {
        try {
            writeRow(ExportColumns.HEADERS);
            out.flush();
        } catch (IOException e) {
            throw new ExportWriteException("Failed to write CSV header", e);
        }
    }

    @Override
    public void writeRows(List<ExportIssueRow> rows) {
        try {
            for (ExportIssueRow row : rows) {
                writeRow(ExportColumns.toCells(row, identifierPrefix));
            }
            out.flush();
        } catch (IOException e) {
            throw new ExportWriteException("Failed to write CSV batch of " + rows.size() + " rows", e);
        }
    }

    private void writeRow(List<String> cells) throws IOException {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                out.write(SEPARATOR);
            }
            out.write(escape(cells.get(i)));
        }
        out.write(LINE_END);
    }

    private String escape(String value) {
        if (value == null) {
            return "";
        }
        boolean needsQuoting = value.indexOf(SEPARATOR) >= 0
                || value.indexOf(QUOTE) >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        if (!needsQuoting) {
            return value;
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append(QUOTE);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == QUOTE) {
                sb.append(QUOTE).append(QUOTE);
            } else {
                sb.append(c);
            }
        }
        sb.append(QUOTE);
        return sb.toString();
    }

    @Override
    public void close() throws IOException {
        if (out != null) {
            out.flush();
            out.close();
        }
    }

    /** Unchecked carrier so IO failures during streaming propagate to the caller cleanly. */
    public static class ExportWriteException extends RuntimeException {
        public ExportWriteException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
