package com.litetask.core.application.issue.export;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class IssueXlsxWriterTest {

    private ExportIssueRow row(int number, String title) {
        return new ExportIssueRow(number, title, "desc", "DONE", "HIGH",
                "Adam", "bug", null, null, "Adam",
                LocalDateTime.of(2026, 6, 1, 9, 0), LocalDateTime.of(2026, 6, 2, 10, 0));
    }

    private Sheet writeAndRead(ExportIssueRow... rows) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (IssueXlsxWriter writer = new IssueXlsxWriter(out, "LTS")) {
            writer.writeHeader();
            // Write in multiple small batches to exercise the SXSSF window flush path.
            for (ExportIssueRow r : rows) {
                writer.writeRows(List.of(r));
            }
        }
        try (Workbook read = new XSSFWorkbook(new ByteArrayInputStream(out.toByteArray()))) {
            return read.getSheet("Issues");
        }
    }

    @Test
    void writesHeaderAndRows() throws Exception {
        Sheet sheet = writeAndRead(row(1, "First"), row(2, "Second"));
        Row header = sheet.getRow(0);
        assertThat(header.getCell(0).getStringCellValue()).isEqualTo("Issue Key");
        assertThat(header.getCell(2).getStringCellValue()).isEqualTo("Title");

        assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("LTS-1");
        assertThat(sheet.getRow(1).getCell(2).getStringCellValue()).isEqualTo("First");
        assertThat(sheet.getRow(2).getCell(0).getStringCellValue()).isEqualTo("LTS-2");
    }

    @Test
    void windowFlushesBeyondWindowSizeWithoutLosingRows() throws Exception {
        // WINDOW_ROWS is 100; writing 250 rows forces several on-disk window flushes. All rows must
        // still be present in the produced file — the streaming write must not drop flushed rows.
        ExportIssueRow[] rows = new ExportIssueRow[250];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = row(i + 1, "T" + i);
        }
        Sheet sheet = writeAndRead(rows);
        assertThat(sheet.getLastRowNum()).isEqualTo(250); // header + 250 data rows
        assertThat(sheet.getRow(250).getCell(0).getStringCellValue()).isEqualTo("LTS-250");
        assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("LTS-1");
    }
}
