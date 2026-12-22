package com.litetask.core.dto.event;

import java.util.UUID;

/**
 * Common contract for export terminal events published by core-service through the outbox
 * ({@code export.issues.completed} / {@code export.issues.failed}). Lets
 * {@code OutboxEventPublisher} extract aggregate metadata uniformly.
 */
public interface ExportTerminationEvent {
    UUID exportJobId();
    UUID workspaceId();
    UUID projectId();
    UUID requesterId();
}
