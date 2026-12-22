package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/projects/{projectId}/issue-states} (create issue state):
 * defines a new workflow state within a project's issue state machine.
 */
@Schema(description = "CreateIssueStateRequest")
public record CreateIssueStateRequest(
    /** State name. */
    @NotBlank(message = "State name cannot be blank")
    @Size(max = 64, message = "State name must be at most 64 characters")
    String name,

    /** State category: BACKLOG, STARTED, COMPLETED, or CANCELLED. */
    @NotBlank(message = "State category cannot be blank")
    @Pattern(regexp = "BACKLOG|STARTED|COMPLETED|CANCELLED", message = "State category must be one of BACKLOG, STARTED, COMPLETED, CANCELLED")
    String category,

    /** State color as a hex value such as #2F80ED. */
    @Pattern(regexp = "^#[0-9A-Fa-f]{6}$", message = "Color must be a hex color like #2F80ED")
    String color,

    /** Sort position of the state in the workflow; cannot be negative. */
    @Min(value = 0, message = "Sort order cannot be negative")
    Integer sortOrder,

    /** Whether this is the default state of the project. */
    Boolean isDefault
) {}
