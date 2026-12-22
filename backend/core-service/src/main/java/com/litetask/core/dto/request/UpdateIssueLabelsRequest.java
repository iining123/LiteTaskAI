package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * Request body for the replace-issue-labels operation. Carries the complete set of label
 * IDs to be applied to an existing issue.
 */
@Schema(description = "UpdateIssueLabelsRequest")
public record UpdateIssueLabelsRequest(List<UUID> labelIds) {}
