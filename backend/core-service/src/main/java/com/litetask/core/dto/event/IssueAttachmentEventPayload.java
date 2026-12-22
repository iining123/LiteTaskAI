package com.litetask.core.dto.event;

import java.util.UUID;

/**
 * Payload of {@code file.issue_attachment.created} / {@code file.issue_attachment.deleted} —
 * published by infra-service when an issue attachment is uploaded or soft-deleted, consumed by
 * core-service's {@code CoreIssueAttachmentCountWorker} to maintain the denormalized
 * {@code core.issues.attachment_count} counter.
 *
 * <p>core only needs {@code issueId}; {@code fileId} and {@code actorId} are carried for tracing.
 * Field names mirror infra-service's {@code IssueAttachmentEventPayload} so Jackson deserializes
 * the enveloped JSON without a shared type.
 *
 * @param issueId id of the issue the attachment belongs to (the only field core uses)
 * @param fileId  id of the attachment file in infra-service (carried for tracing)
 * @param actorId id of the user who uploaded or removed the attachment (carried for tracing)
 */
public record IssueAttachmentEventPayload(
        UUID issueId,
        UUID fileId,
        UUID actorId
) {}
