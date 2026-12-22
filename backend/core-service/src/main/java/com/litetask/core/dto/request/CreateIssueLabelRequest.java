package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/projects/{projectId}/issue-labels} (create issue label):
 * defines a new label with a name and optional color.
 */
@Schema(description = "CreateIssueLabelRequest")
public record CreateIssueLabelRequest(
    /** Label name. */
    @NotBlank(message = "Label name cannot be blank")
    @Size(max = 255, message = "Label name must be at most 255 characters")
    String name,

    /** Label color as a hex value such as #EB5757. */
    @Pattern(regexp = "^#[0-9A-Fa-f]{6}$", message = "Color must be a hex color like #EB5757")
    String color
) {}
