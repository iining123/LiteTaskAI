package com.litetask.core.controller;

import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.comment.CommentApplicationService;
import com.litetask.core.dto.request.AddReactionRequest;
import com.litetask.core.dto.request.CreateCommentRequest;
import com.litetask.core.dto.request.UpdateCommentRequest;
import com.litetask.core.dto.response.CommentResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Comment endpoints under {@code /api/v1}: CRUD for issue comments, emoji reactions, and the
 * soft-delete trash/restore lifecycle (30-day purge window; delete/restore requires the comment
 * author or a PROJECT_ADMIN). Comments are scoped to their parent issue via
 * {@code /issues/{issueId}/comments}. Delegates to {@link CommentApplicationService}.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
@Tag(name = "Core - Comments", description = "Issue comments, mentions, and reactions")
public class CommentController {

    private final CommentApplicationService commentApplicationService;

    @PostMapping("/issues/{issueId}/comments")
    @Operation(summary = "Create issue comment")
    public CommentResponse createComment(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @Valid @RequestBody CreateCommentRequest request
    ) {
        return commentApplicationService.createComment(issueId, request);
    }

    @GetMapping("/issues/{issueId}/comments")
    @Operation(summary = "List issue comments")
    public PageResult<CommentResponse> listComments(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size
    ) {
        return commentApplicationService.listComments(issueId, page, size);
    }

    @PatchMapping("/comments/{commentId}")
    @Operation(summary = "Update comment")
    public CommentResponse updateComment(
            @Parameter(description = "Comment id") @PathVariable("commentId") UUID commentId,
            @Valid @RequestBody UpdateCommentRequest request
    ) {
        return commentApplicationService.updateComment(commentId, request);
    }

    @DeleteMapping("/comments/{commentId}")
    @Operation(summary = "Delete comment",
            description = "Soft-deletes the comment: it disappears from the issue's comment list "
                    + "immediately and becomes restorable from the trash for 30 days. A repeat delete "
                    + "is idempotent (does not extend the purge deadline). Requires the comment author "
                    + "or a PROJECT_ADMIN; the parent issue must be active.")
    public void deleteComment(@Parameter(description = "Comment id") @PathVariable("commentId") UUID commentId) {
        commentApplicationService.deleteComment(commentId);
    }

    @GetMapping("/issues/{issueId}/comments/trash")
    @Operation(summary = "List soft-deleted comments (trash)",
            description = "Returns the issue's recoverable soft-deleted comments, newest-deleted first. "
                    + "Requires PROJECT_ADMIN; the issue must be active. Each item carries the purge "
                    + "deadline and a restorable flag.")
    public PageResult<TrashItemResponse> listCommentTrash(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {
        return commentApplicationService.listCommentTrash(issueId, page, size);
    }

    @PostMapping("/comments/{commentId}/restore")
    @Operation(summary = "Restore a soft-deleted comment",
            description = "Restores a comment from the trash. Allowed only while now < purge_after "
                    + "(30-day window), when the parent issue/project/workspace are still active, and "
                    + "when the caller is the comment author or a PROJECT_ADMIN. Expired restore "
                    + "returns HTTP 410 Gone; a deleted parent returns HTTP 409.")
    @ApiResponses({
            @ApiResponse(responseCode = "403", description = "Caller is not the comment author or a PROJECT_ADMIN"),
            @ApiResponse(responseCode = "404", description = "Comment not found in trash"),
            @ApiResponse(responseCode = "409", description = "Parent issue, project, or workspace is deleted"),
            @ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public CommentResponse restoreComment(@Parameter(description = "Comment id") @PathVariable("commentId") UUID commentId) {
        return commentApplicationService.restoreComment(commentId);
    }

    @PostMapping("/comments/{commentId}/reactions")
    @Operation(summary = "Add comment reaction")
    public CommentResponse.ReactionVO addReaction(
            @Parameter(description = "Comment id") @PathVariable("commentId") UUID commentId,
            @Valid @RequestBody AddReactionRequest request
    ) {
        return commentApplicationService.addReaction(commentId, request);
    }

    @DeleteMapping("/comments/{commentId}/reactions")
    @Operation(summary = "Remove comment reaction")
    public void removeReaction(
            @Parameter(description = "Comment id") @PathVariable("commentId") UUID commentId,
            @Parameter(description = "Reaction emoji") @RequestParam("emoji") String emoji
    ) {
        commentApplicationService.removeReaction(commentId, emoji);
    }
}
