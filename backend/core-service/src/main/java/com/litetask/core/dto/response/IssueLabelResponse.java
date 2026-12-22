package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * An issue label, returned by the issue-label endpoints under {@code /api/v1}: list
 * ({@code GET /projects/{projectId}/issue-labels}), create ({@code POST /projects/{projectId}/issue-labels}),
 * update ({@code PATCH /issue-labels/{labelId}}), and restore ({@code POST /issue-labels/{labelId}/restore}).
 * Also embedded in {@link IssueDetailResponse} and {@link IssueListItemResponse}.
 *
 * @param id        label id
 * @param projectId id of the project the label belongs to
 * @param name      label name
 * @param color     label color
 */
@Schema(description = "IssueLabelResponse")
public record IssueLabelResponse(
    UUID id,
    UUID projectId,
    String name,
    String color
) {}
