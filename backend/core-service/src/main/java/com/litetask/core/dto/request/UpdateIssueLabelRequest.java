package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Request body for the update-issue-label operation. Carries the issue-label fields that
 * can be changed on an existing label definition.
 */
@Schema(description = "UpdateIssueLabelRequest")
public record UpdateIssueLabelRequest(
    /** The updated label name; up to 255 characters and must not be blank. */
    @Size(max = 255, message = "Label name must be at most 255 characters")
    @Pattern(regexp = ".*\\S.*", message = "Label name cannot be blank")
    String name,

    /** The updated label color as a hex value, e.g. #EB5757. */
    @Pattern(regexp = "^#[0-9A-Fa-f]{6}$", message = "Color must be a hex color like #EB5757")
    String color
) {}
