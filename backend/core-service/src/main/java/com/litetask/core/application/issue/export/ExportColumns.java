package com.litetask.core.application.issue.export;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared column layout for CSV and XLSX exports, so both formats stay in lock-step.
 *
 * <p>The issue key is composed as {@code <identifier>-<number>} using the project identifier passed
 * to the writers (e.g. {@code LTS-42}); dates use ISO-8601 strings so they sort and parse cleanly.
 */
public final class ExportColumns {

    /**
     * Column headers shared by both writers, in the same order {@link #toCells(ExportIssueRow, String)}
     * produces cell values.
     */
    public static final List<String> HEADERS = List.of(
            "Issue Key", "Number", "Title", "Description", "State", "Priority",
            "Assignees", "Labels", "Start Date", "Due Date", "Created By", "Created At", "Updated At");

    private ExportColumns() {}

    /** Renders a row into ordered cell values, composing the key from the project identifier. */
    public static List<String> toCells(ExportIssueRow row, String identifierPrefix) {
        List<String> cells = new ArrayList<>(HEADERS.size());
        cells.add(composeKey(identifierPrefix, row.number()));
        cells.add(Integer.toString(row.number()));
        cells.add(row.title());
        cells.add(row.description());
        cells.add(row.stateName());
        cells.add(row.priority());
        cells.add(row.assignees());
        cells.add(row.labels());
        cells.add(formatDate(row.startDate()));
        cells.add(formatDate(row.dueDate()));
        cells.add(row.createdByName());
        cells.add(formatDateTime(row.createdAt()));
        cells.add(formatDateTime(row.updatedAt()));
        return cells;
    }

    private static String composeKey(String identifierPrefix, int number) {
        String prefix = (identifierPrefix == null || identifierPrefix.isBlank()) ? "ISSUE" : identifierPrefix;
        return prefix + "-" + number;
    }

    private static String formatDate(LocalDate date) {
        return date == null ? "" : date.toString();
    }

    private static String formatDateTime(LocalDateTime dateTime) {
        return dateTime == null ? "" : dateTime.toString();
    }
}
