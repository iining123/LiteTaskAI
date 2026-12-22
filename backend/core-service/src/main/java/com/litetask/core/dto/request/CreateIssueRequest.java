package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Request body for {@code POST /api/v1/projects/{projectId}/issues} (create issue): describes a
 * new issue within a project, including its state, priority, assignees, labels, and date range.
 */
@Schema(description = "CreateIssueRequest")
public record CreateIssueRequest(
    /** Issue title. */
    @NotBlank(message = "Title cannot be blank")
    @Size(max = 255, message = "Title must be at most 255 characters")
    String title,

    /** Detailed issue description. */
    @Size(max = 10000, message = "Description must be at most 10000 characters")
    String description,

    /** Id of the workflow state the issue starts in. */
    UUID stateId,

    /** Issue priority: URGENT, HIGH, MEDIUM, or LOW. */
    @Pattern(regexp = "URGENT|HIGH|MEDIUM|LOW", message = "Priority must be one of URGENT, HIGH, MEDIUM, LOW")
    String priority,

    /** Users assigned to the issue. */
    List<UUID> assigneeIds,

    /** Labels applied to the issue. */
    List<UUID> labelIds,

    /** Planned start date of the issue. */
    LocalDate startDate,

    /** Planned due date of the issue. */
    LocalDate dueDate
) {}
