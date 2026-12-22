package com.litetask.core.application.issue.export;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExportColumnsTest {

    private ExportIssueRow row() {
        return new ExportIssueRow(42, "Fix login", "desc", "DONE", "HIGH",
                "Adam, Bella", "bug, urgent", LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 10),
                "Adam", LocalDateTime.of(2026, 6, 1, 9, 0), LocalDateTime.of(2026, 6, 2, 10, 30));
    }

    @Test
    void toCellsComposesIssueKeyFromIdentifierAndNumber() {
        List<String> cells = ExportColumns.toCells(row(), "LTS");
        assertThat(cells.get(0)).isEqualTo("LTS-42");
        assertThat(cells.get(1)).isEqualTo("42");
        assertThat(cells.get(2)).isEqualTo("Fix login");
        assertThat(cells).hasSize(ExportColumns.HEADERS.size());
    }

    @Test
    void toCellsFallsBackToIssueWhenIdentifierMissing() {
        List<String> cells = ExportColumns.toCells(row(), "");
        assertThat(cells.get(0)).isEqualTo("ISSUE-42");
    }

    @Test
    void headersCoverExpectedColumns() {
        assertThat(ExportColumns.HEADERS).containsExactly(
                "Issue Key", "Number", "Title", "Description", "State", "Priority",
                "Assignees", "Labels", "Start Date", "Due Date", "Created By", "Created At", "Updated At");
    }

    @Test
    void datesRenderAsIso8601() {
        List<String> cells = ExportColumns.toCells(row(), "LTS");
        assertThat(cells.get(8)).isEqualTo("2026-06-01");
        assertThat(cells.get(9)).isEqualTo("2026-06-10");
        assertThat(cells.get(11)).startsWith("2026-06-01T09:00");
    }

    @Test
    void nullDatesRenderAsEmpty() {
        ExportIssueRow r = new ExportIssueRow(1, "t", "d", "s", "p", "", "",
                null, null, "u", null, null);
        List<String> cells = ExportColumns.toCells(r, "X");
        assertThat(cells.get(8)).isEmpty();
        assertThat(cells.get(9)).isEmpty();
        assertThat(cells.get(11)).isEmpty();
        assertThat(cells.get(12)).isEmpty();
    }
}
