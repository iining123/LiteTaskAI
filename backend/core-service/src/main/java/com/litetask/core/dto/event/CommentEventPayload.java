package com.litetask.core.dto.event;

import java.util.List;
import java.util.UUID;

/**
 * Payload of comment events published by core-service through the outbox: the domain/notification
 * events ({@code comment.created}, {@code comment.updated}, {@code comment.mentioned},
 * {@code notification.comment.mentioned}) and the RAG events ({@code rag.comment.index} /
 * {@code rag.comment.delete}) consumed by ai-service's {@code RagIndexConsumer} to index or delete
 * the comment's vector embedding.
 *
 * @param commentId        id of the comment
 * @param issueId          id of the parent issue
 * @param workspaceId      id of the workspace the issue belongs to
 * @param projectId        id of the project the issue belongs to
 * @param actorId          id of the user who performed the action
 * @param content          the comment text
 * @param mentionedUserIds ids of users mentioned in the comment
 */
public record CommentEventPayload(
    UUID commentId,
    UUID issueId,
    UUID workspaceId,
    UUID projectId,
    UUID actorId,
    String content,
    List<UUID> mentionedUserIds
) {}
