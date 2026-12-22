package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * Request body for the replace-issue-assignees operation. Carries the complete set of
 * assignee IDs to be set on an existing issue.
 */
@Schema(description = "UpdateIssueAssigneesRequest")
public record UpdateIssueAssigneesRequest(List<UUID> assigneeIds) {}
