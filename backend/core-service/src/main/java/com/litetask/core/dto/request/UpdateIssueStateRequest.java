package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Request body for the update-issue-state operation. Carries the issue-state fields that
 * can be changed on an existing state definition; only the provided (non-null) fields
 * are applied.
 */
@Schema(description = "UpdateIssueStateRequest")
public record UpdateIssueStateRequest(
    /** The updated state name; up to 64 characters and must not be blank. */
    @Size(max = 64, message = "State name must be at most 64 characters")
    @Pattern(regexp = ".*\\S.*", message = "State name cannot be blank")
    String name,

    /** The updated state category; one of BACKLOG, STARTED, COMPLETED, CANCELLED. */
    @Pattern(regexp = "BACKLOG|STARTED|COMPLETED|CANCELLED", message = "State category must be one of BACKLOG, STARTED, COMPLETED, CANCELLED")
    String category,

    /** The updated state color as a hex value, e.g. #2F80ED. */
    @Pattern(regexp = "^#[0-9A-Fa-f]{6}$", message = "Color must be a hex color like #2F80ED")
    String color,

    /** The updated display sort order of the state; must be non-negative. */
    @Min(value = 0, message = "Sort order cannot be negative")
    Integer sortOrder,

    /** Whether this state should be the project's default state. */
    Boolean isDefault
) {}
