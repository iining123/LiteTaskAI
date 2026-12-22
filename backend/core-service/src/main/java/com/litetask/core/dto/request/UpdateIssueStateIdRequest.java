package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/**
 * Request body for the change-issue-state operation. Carries the ID of the state an
 * existing issue should be moved to.
 */
@Schema(description = "UpdateIssueStateIdRequest")
public record UpdateIssueStateIdRequest(
    /** The ID of the state the issue should be moved to; required. */
    @NotNull(message = "State ID is required")
    UUID stateId
) {}
