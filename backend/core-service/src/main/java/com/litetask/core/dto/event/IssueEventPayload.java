package com.litetask.core.dto.event;

import java.util.List;
import java.util.UUID;

/**
 * Payload of issue change events published by core-service through the outbox: the domain/notification
 * events ({@code issue.created}, {@code issue.updated}, {@code issue.state.changed},
 * {@code notification.issue.assigned}, {@code notification.issue.state.changed}) and the RAG events
 * ({@code rag.issue.index} / {@code rag.issue.delete}) consumed by ai-service's
 * {@code RagIndexConsumer} to index or delete the issue's vector embedding.
 *
 * @param issueId      id of the issue
 * @param workspaceId  id of the workspace the issue belongs to
 * @param projectId    id of the project the issue belongs to
 * @param actorId      id of the user who performed the action
 * @param title        current issue title
 * @param priority     current issue priority
 * @param stateId      current state id
 * @param oldStateId   previous state id, or null when the event is not a state change
 * @param newStateId   state id after a state change (equals {@code stateId} on create/update)
 * @param assigneeIds  ids of the issue's assignees
 * @param labelIds     ids of the issue's labels
 */
public record IssueEventPayload(
    UUID issueId,
    UUID workspaceId,
    UUID projectId,
    UUID actorId,
    String title,
    String priority,
    UUID stateId,
    UUID oldStateId,
    UUID newStateId,
    List<UUID> assigneeIds,
    List<UUID> labelIds
) {}
