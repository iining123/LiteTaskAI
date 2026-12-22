package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * A project workflow state, returned by the issue-state endpoints under {@code /api/v1}: create
 * ({@code POST /projects/{projectId}/issue-states}), update ({@code PATCH /issue-states/{stateId}}),
 * restore ({@code POST /issue-states/{stateId}/restore}), and list
 * ({@code GET /projects/{projectId}/issue-states}).
 *
 * @param id        state id
 * @param projectId id of the project the state belongs to
 * @param name      state name
 * @param category  category of the state
 * @param color     state color
 * @param sortOrder ordering of the state in the project's workflow
 * @param isDefault whether the state is the project's default state
 */
@Schema(description = "IssueStateResponse")
public record IssueStateResponse(
    UUID id,
    UUID projectId,
    String name,
    String category,
    String color,
    Integer sortOrder,
    Boolean isDefault
) {}
