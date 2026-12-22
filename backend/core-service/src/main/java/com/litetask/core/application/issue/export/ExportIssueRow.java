package com.litetask.core.application.issue.export;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * A single flattened, enriched issue row ready to be written to CSV/XLSX. Built in batches by
 * {@link ExportIssueQueryService} so the writers never hold raw entities or issue DB round-trips.
 *
 * <p>The human-readable issue key ({@code <project-identifier>-<number>}) is composed by the writers
 * from {@link #number()} and the project identifier passed to them — kept out of the row so the row
 * stays a pure projection of one issue.
 */
public record ExportIssueRow(
        int number,
        String title,
        String description,
        String stateName,
        String priority,
        String assignees,
        String labels,
        LocalDate startDate,
        LocalDate dueDate,
        String createdByName,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {}
