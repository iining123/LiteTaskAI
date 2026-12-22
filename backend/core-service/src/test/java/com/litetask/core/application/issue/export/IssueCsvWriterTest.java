package com.litetask.core.application.issue.export;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IssueCsvWriterTest {

    private ExportIssueRow row(int number, String title) {
        return new ExportIssueRow(number, title, "", "DONE", "HIGH",
                "", "", null, null, "Adam", LocalDateTime.of(2026, 6, 1, 9, 0), LocalDateTime.of(2026, 6, 1, 9, 0));
    }

    private String write(ExportIssueRow... rows) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (IssueCsvWriter writer = new IssueCsvWriter(out, "LTS")) {
            writer.writeHeader();
            writer.writeRows(List.of(rows));
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void writesHeaderAndRows() throws Exception {
        String csv = write(row(1, "First"), row(2, "Second"));
        String[] lines = csv.split("\r\n");
        assertThat(lines[0]).isEqualTo("Issue Key,Number,Title,Description,State,Priority,Assignees,Labels,Start Date,Due Date,Created By,Created At,Updated At");
        assertThat(lines[1]).startsWith("LTS-1,1,First,");
        assertThat(lines[2]).startsWith("LTS-2,2,Second,");
        assertThat(csv).endsWith("\r\n");
    }

    @Test
    void quotesFieldsNeedingEscapingAndDoublesEmbeddedQuotes() throws Exception {
        String csv = write(row(1, "Hello, \"world\"\nline"));
        // The whole title cell must be quoted, the embedded quote doubled, and the newline preserved.
        assertThat(csv).contains("\"Hello, \"\"world\"\"\nline\"");
    }

    @Test
    void flushesPerBatchSoMemoryStaysBounded() throws Exception {
        // A large export should never accumulate the full result set; the writer only ever holds the
        // current batch plus the buffered stream. Here we just confirm many rows round-trip correctly.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (IssueCsvWriter writer = new IssueCsvWriter(out, "LTS")) {
            writer.writeHeader();
            for (int i = 0; i < 500; i++) {
                writer.writeRows(List.of(row(i + 1, "T" + i)));
            }
        }
        long dataLines = out.toString(StandardCharsets.UTF_8).lines().count();
        assertThat(dataLines).isEqualTo(1 /* header */ + 500);
    }
}
