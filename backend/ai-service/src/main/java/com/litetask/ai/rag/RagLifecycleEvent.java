package com.litetask.ai.rag;

import java.util.UUID;

/**
 * Parsed form of a Core lifecycle event ({@code issue.deleted} / {@code issue.restored} /
 * {@code *.purged} and the project/workspace variants) consumed by ai-service from
 * {@code work.event.exchange} (task card F).
 *
 * <p>Mirrors the fields of core's {@code ResourceLifecycleEventPayload} that ai-service needs, but
 * ai-service does NOT depend on core's DTO module (it parses the envelope's JSON payload by name,
 * like {@code RagIndexConsumer} does for the single-source {@code rag.*} events). {@code parentId}
 * is carried for completeness but not currently used by the RAG scope logic.
 */
public record RagLifecycleEvent(
        UUID eventId,
        String resourceType,
        UUID resourceId,
        UUID workspaceId,
        UUID projectId,
        UUID parentId,
        UUID actorId,
        String operation,
        long lifecycleVersion
) {
}
