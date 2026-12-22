package com.litetask.core.application.issue;

import com.litetask.common.mq.MqConstants;
import com.litetask.core.application.consumed.CoreConsumedEventService;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import com.litetask.core.infrastructure.mq.CoreIssueAttachmentMqConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Applies attachment-count deltas to {@code core.issues} from infra-service's
 * {@code file.issue_attachment.created/deleted} events.
 *
 * <p>{@link #apply} is {@code @Transactional} and claims the event idempotently BEFORE the delta so
 * the claim and the {@code +1/-1} commit atomically: if the UPDATE fails the claim rolls back too,
 * so a redelivery re-claims and re-applies (no lost increment). {@link CoreConsumedEventService#claim}
 * carries no {@code @Transactional} of its own and is documented as safe to invoke from an open
 * transaction, so it joins this method's transaction rather than committing independently.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IssueAttachmentCountService {

    private final CoreConsumedEventService consumedEventService;
    private final IssueMapper issueMapper;

    /**
     * Applies a {@code +1}/{@code -1} attachment-count delta to {@code core.issues} for an
     * infra-service attachment event. The event is claimed idempotently before the delta (see class
     * docs), so a redelivered event is skipped; an unknown {@code eventType} is logged and no-op.
     *
     * @param eventId   the infra-service event id used for the idempotency claim
     * @param eventType {@link MqConstants#FILE_ISSUE_ATTACHMENT_CREATED} for an insert or
     *                  {@link MqConstants#FILE_ISSUE_ATTACHMENT_DELETED} for a delete
     * @param issueId   the issue whose denormalized count is adjusted
     */
    @Transactional
    public void apply(UUID eventId, String eventType, UUID issueId) {
        boolean claimed = consumedEventService.claim(
                eventId, CoreIssueAttachmentMqConfig.ISSUE_ATTACHMENT_CONSUMER, eventType);
        if (!claimed) {
            log.info("Skipping duplicate attachment-count event {} eventId={}", eventType, eventId);
            return;
        }
        switch (eventType) {
            case MqConstants.FILE_ISSUE_ATTACHMENT_CREATED -> {
                int rows = issueMapper.incrementAttachmentCount(issueId);
                log.info("Applied attachment +1 issueId={} affected={}", issueId, rows);
            }
            case MqConstants.FILE_ISSUE_ATTACHMENT_DELETED -> {
                int rows = issueMapper.decrementAttachmentCount(issueId);
                log.info("Applied attachment -1 issueId={} affected={}", issueId, rows);
            }
            default -> log.warn("Unknown attachment-count event type {} eventId={} — claimed but no-op",
                    eventType, eventId);
        }
    }
}
