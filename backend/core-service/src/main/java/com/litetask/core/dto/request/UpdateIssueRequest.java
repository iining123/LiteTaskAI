package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * Request body for the update-issue operation. Carries the issue fields that can be
 * changed; only the provided (non-null) fields are applied.
 */
@Schema(description = "UpdateIssueRequest")
public record UpdateIssueRequest(
    /** The updated issue title; up to 255 characters and must not be blank. */
    @Size(max = 255, message = "Title must be at most 255 characters")
    @Pattern(regexp = ".*\\S.*", message = "Title cannot be blank")
    String title,

    /** The updated issue description; up to 10000 characters. */
    @Size(max = 10000, message = "Description must be at most 10000 characters")
    String description,

    /** The updated priority; one of URGENT, HIGH, MEDIUM, LOW. */
    @Pattern(regexp = "URGENT|HIGH|MEDIUM|LOW", message = "Priority must be one of URGENT, HIGH, MEDIUM, LOW")
    String priority,

    /** The updated start date of the issue. */
    LocalDate startDate,
    /** The updated due date of the issue. */
    LocalDate dueDate
) {}
