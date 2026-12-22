package com.litetask.core.dto.event;

import java.time.Instant;
import java.util.UUID;

/**
 * Unified payload for recoverable-delete lifecycle events published through Core's
 * {@code local_outbox_events} (see planned/litetask-30-day-delete-retention-vibe-coding-plan.md
 * §7.1).
 *
 * <p>One payload shape serves every resource type's {@code *.deleted} / {@code *.restored} /
 * {@code *.purged} events ({@code issue.deleted}, {@code issue.restored}, ...). It carries only IDs,
 * scope and time - never business content (no Issue title, no Comment body, no file bytes), so the
 * outbox ledger stays free of user content.
 *
 * <p>{@code operation} is the plain string {@code "DELETED"} / {@code "RESTORED"} / {@code "PURGED"}
 * (NOT a Java/DB enum migration); {@code lifecycleVersion} is the post-operation per-row version so
 * consumers can reject out-of-order events (a consumer only accepts an event whose
 * {@code lifecycleVersion} is greater than the last one it applied for that resource).
 *
 * <p>{@link com.litetask.core.application.outbox.OutboxEventPublisher} has a dedicated
 * {@code instanceof ResourceLifecycleEventPayload} branch that extracts
 * {@code aggregateType = resourceType}, {@code aggregateId = resourceId}, {@code workspaceId},
 * {@code projectId} and {@code actorId}; without that branch the event would silently land as
 * {@code aggregateType = "Unknown"}.
 *
 * @param resourceType       type of the resource, e.g. {@code "issue"} or {@code "comment"}
 * @param resourceId         id of the resource the event concerns
 * @param workspaceId        id of the workspace the resource belongs to
 * @param projectId          id of the project the resource belongs to
 * @param parentId           id of the parent resource, if any
 * @param actorId            id of the user who performed the operation
 * @param operation          the operation applied, one of {@code "DELETED"} / {@code "RESTORED"} /
 *                           {@code "PURGED"}
 * @param lifecycleVersion   post-operation per-row version so consumers can reject out-of-order events
 * @param deletedAt          timestamp of the soft-delete
 * @param purgeAfter         earliest timestamp after which the deleted row may be purged
 */
public record ResourceLifecycleEventPayload(
        String resourceType,
        UUID resourceId,
        UUID workspaceId,
        UUID projectId,
        UUID parentId,
        UUID actorId,
        String operation,
        long lifecycleVersion,
        Instant deletedAt,
        Instant purgeAfter
) {
}
