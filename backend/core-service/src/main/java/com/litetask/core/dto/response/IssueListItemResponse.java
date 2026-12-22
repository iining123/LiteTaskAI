package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * One row in the paginated project issue list, returned by
 * {@code GET /api/v1/projects/{projectId}/issues}.
 *
 * @param id              issue id
 * @param workspaceId     id of the workspace the issue belongs to
 * @param projectId       id of the project the issue belongs to
 * @param number          sequential issue number within the project
 * @param issueKey        human-readable issue key (project identifier + number)
 * @param title           issue title
 * @param state           current workflow state
 * @param priority        issue priority
 * @param assignees       users assigned to the issue
 * @param labels          labels applied to the issue
 * @param commentCount    number of comments on the issue
 * @param attachmentCount number of attachments on the issue
 * @param dueDate         due date
 * @param createdAt       when the issue was created
 * @param updatedAt       when the issue was last updated
 */
@Schema(description = "IssueListItemResponse")
public record IssueListItemResponse(
    UUID id,
    UUID workspaceId,
    UUID projectId,
    Integer number,
    String issueKey,
    String title,
    IssueStateVO state,
    String priority,
    List<AssigneeVO> assignees,
    List<IssueLabelResponse> labels,
    int commentCount,
    int attachmentCount,
    LocalDate dueDate,
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {
    @Schema(description = "IssueStateVO")
public record IssueStateVO(UUID id, String name, String category) {}
    @Schema(description = "AssigneeVO")
public record AssigneeVO(UUID userId, String displayName, String avatarUrl) {}
}
