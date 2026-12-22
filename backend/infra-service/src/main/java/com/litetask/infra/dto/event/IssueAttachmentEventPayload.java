package com.litetask.infra.dto.event;

import java.util.UUID;

/**
 * Payload for the {@code file.issue_attachment.created} / {@code file.issue_attachment.deleted}
 * events, enveloped by {@code EventEnvelope} and published to {@code file.exchange} so core-service
 * can keep the denormalized {@code core.issues.attachment_count} counter in sync. core only needs
 * {@code issueId} (the delta direction is conveyed by the event type), but {@code fileId} and
 * {@code actorId} are included for tracing/debugging — mirroring {@link RagDocumentEventPayload}.
 */
public record IssueAttachmentEventPayload(
        /** ID of the issue whose attachment count changed. */
        UUID issueId,
        /** ID of the uploaded or deleted attachment file. */
        UUID fileId,
        /** ID of the user who triggered the change. */
        UUID actorId
) {}
