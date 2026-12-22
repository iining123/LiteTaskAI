package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Full detail of an issue, returned by the issue endpoints under {@code /api/v1}: create
 * ({@code POST /projects/{projectId}/issues}), get detail ({@code GET /issues/{issueId}}), update
 * ({@code PATCH /issues/{issueId}}), restore ({@code POST /issues/{issueId}/restore}), and the
 * state / assignee / label update operations.
 *
 * @param id              issue id
 * @param workspaceId     id of the workspace the issue belongs to
 * @param projectId       id of the project the issue belongs to
 * @param number          sequential issue number within the project
 * @param issueKey        human-readable issue key (project identifier + number)
 * @param title           issue title
 * @param description     issue description
 * @param state           current workflow state
 * @param priority        issue priority
 * @param createdBy       user who created the issue
 * @param assignees       users assigned to the issue
 * @param labels          labels applied to the issue
 * @param startDate       planned start date
 * @param dueDate         due date
 * @param commentCount    number of comments on the issue
 * @param attachmentCount number of attachments on the issue
 * @param subscribed      whether the current user is subscribed to the issue
 * @param activities      activity history of the issue
 * @param createdAt       when the issue was created
 * @param updatedAt       when the issue was last updated
 */
@Schema(description = "IssueDetailResponse")
public record IssueDetailResponse(
    UUID id,
    UUID workspaceId,
    UUID projectId,
    Integer number,
    String issueKey,
    String title,
    String description,
    IssueStateResponse state,
    String priority,
    CreatedByVO createdBy,
    List<AssigneeVO> assignees,
    List<IssueLabelResponse> labels,
    LocalDate startDate,
    LocalDate dueDate,
    int commentCount,
    int attachmentCount,
    boolean subscribed,
    List<IssueActivityResponse> activities,
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {
    @Schema(description = "CreatedByVO")
public record CreatedByVO(UUID userId, String displayName) {}
    @Schema(description = "AssigneeVO")
public record AssigneeVO(UUID userId, String displayName, String avatarUrl) {}
}
