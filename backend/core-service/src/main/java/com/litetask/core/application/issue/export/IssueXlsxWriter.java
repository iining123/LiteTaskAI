package com.litetask.core.application.issue.export;

import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/**
 * Streaming XLSX writer backed by Apache POI {@link SXSSFWorkbook}.
 *
 * <p>{@link SXSSFWorkbook} keeps only a sliding window of rows in memory (default 100) and spills
 * older rows to disk, so a 10k+ row export stays within a bounded heap — unlike {@code XSSFWorkbook},
 * which materialises the whole sheet. {@link #close()} serialises the workbook to the output stream
 * and then calls {@link SXSSFWorkbook#dispose()} to drop the on-disk spill files.
 */
@Slf4j
public class IssueXlsxWriter implements IssueExportWriter {

    /** Number of rows kept in memory before being flushed to the SXSSF on-disk window. */
    private static final int WINDOW_ROWS = 100;

    private final OutputStream outputStream;
    private final SXSSFWorkbook workbook;
    private final SXSSFSheet sheet;
    private final String identifierPrefix;
    private final CellStyle headerStyle;

    private int nextRow = 0;

    /**
     * Creates a streaming XLSX writer over {@code outputStream} with an SXSSF sliding row window of
     * {@value WINDOW_ROWS} rows and a single sheet named {@code Issues}. Header/bold styling is applied
     * when {@link #writeHeader()} runs; nothing is serialised to {@code outputStream} until
     * {@link #close()}. {@code identifierPrefix} (the project's identifier) is prepended to each issue
     * number to compose its human-readable key; a blank/null prefix falls back to {@code ISSUE}.
     *
     * @param outputStream      target for the serialised workbook; consumed by {@link #close()}
     * @param identifierPrefix  project identifier used to compose issue keys
     */
    public IssueXlsxWriter(OutputStream outputStream, String identifierPrefix) {
        this.outputStream = outputStream;
        this.identifierPrefix = identifierPrefix;
        this.workbook = new SXSSFWorkbook(WINDOW_ROWS);
        this.sheet = workbook.createSheet("Issues");
        this.sheet.setRandomAccessWindowSize(WINDOW_ROWS);
        this.headerStyle = boldStyle(workbook);
    }

    @Override
    public void writeHeader() {
        Row header = sheet.createRow(nextRow++);
        List<String> headers = ExportColumns.HEADERS;
        for (int c = 0; c < headers.size(); c++) {
            var cell = header.createCell(c);
            cell.setCellValue(headers.get(c));
            cell.setCellStyle(headerStyle);
        }
    }

    @Override
    public void writeRows(List<ExportIssueRow> rows) {
        for (ExportIssueRow row : rows) {
            Row out = sheet.createRow(nextRow++);
            List<String> cells = ExportColumns.toCells(row, identifierPrefix);
            for (int c = 0; c < cells.size(); c++) {
                out.createCell(c).setCellValue(cells.get(c));
            }
        }
    }

    /** Serialises the workbook to the output stream and disposes the SXSSF on-disk spill. */
    @Override
    public void close() throws IOException {
        try {
            workbook.write(outputStream);
            outputStream.flush();
        } finally {
            // Drop the temporary sheet-window files even if write threw.
            workbook.dispose();
            workbook.close();
        }
    }

    private static CellStyle boldStyle(Workbook workbook) {
        Font font = workbook.createFont();
        font.setBold(true);
        CellStyle style = workbook.createCellStyle();
        style.setFont(font);
        return style;
    }
}
