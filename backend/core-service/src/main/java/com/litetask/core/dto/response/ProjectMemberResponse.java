package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.core.domain.permission.ProjectRole;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A project membership, returned by the project member endpoints under {@code /api/v1}: list
 * ({@code GET /projects/{projectId}/members}), add ({@code POST /projects/{projectId}/members}), and
 * update role ({@code PATCH /projects/{projectId}/members/{memberId}}).
 *
 * @param id          membership id
 * @param projectId   id of the project
 * @param userId      id of the member user
 * @param email       email of the member user
 * @param displayName display name of the member user
 * @param role        role of the member in the project
 * @param joinedAt    when the member joined the project
 */
@Schema(description = "ProjectMemberResponse")
public record ProjectMemberResponse(
    UUID id,
    UUID projectId,
    UUID userId,
    String email,
    String displayName,
    ProjectRole role,
    LocalDateTime joinedAt
) {}
