package com.litetask.core.application.outbox;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.core.domain.outbox.LocalOutboxEventEntity;
import com.litetask.core.infrastructure.mapper.LocalOutboxEventMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Scheduled compensation job for the local outbox (transactional-outbox pattern). On a fixed delay
 * (default 5s, configured via {@code litetask.outbox.job.delay}) it polls for PENDING/FAILED events
 * whose {@code retryCount} is below 5 and whose {@code nextRetryAt} is null or already due, oldest
 * first (at most 100 per run), and hands each to {@link OutboxEventPublisher#deliverEvent}. It is the
 * fallback path when immediate post-commit delivery fails or never ran (e.g. a crash between commit
 * and the {@code AFTER_COMMIT} listener). It also carries the {@code @EnableScheduling} that activates
 * the application's other scheduled jobs ({@code RetentionPurgeJob} relies on this).
 */
@Slf4j
@Component
@EnableScheduling
@RequiredArgsConstructor
public class OutboxPublisherJob {

    private final LocalOutboxEventMapper outboxEventMapper;
    private final OutboxEventPublisher outboxEventPublisher;

    /**
     * One sweep of due PENDING/FAILED outbox events: selects events with {@code retryCount < 5} and
     * {@code nextRetryAt} null or {@code <= now}, ordered by creation time, at most 100. Each event is
     * delivered via {@link OutboxEventPublisher#deliverEvent}; a failure for one event is logged and
     * does not stop the remaining events.
     */
    @Scheduled(fixedDelayString = "${litetask.outbox.job.delay:5000}")
    public void publishPendingEvents() {
        LocalDateTime now = LocalDateTime.now();
        List<LocalOutboxEventEntity> pendingEvents = outboxEventMapper.selectList(
                Wrappers.<LocalOutboxEventEntity>lambdaQuery()
                        .in(LocalOutboxEventEntity::getStatus, "PENDING", "FAILED")
                        .lt(LocalOutboxEventEntity::getRetryCount, 5)
                        .and(w -> w
                                .isNull(LocalOutboxEventEntity::getNextRetryAt)
                                .or()
                                .le(LocalOutboxEventEntity::getNextRetryAt, now)
                        )
                        .orderByAsc(LocalOutboxEventEntity::getCreatedAt)
                        .last("LIMIT 100")
        );

        if (pendingEvents.isEmpty()) {
            return;
        }

        log.info("Outbox publisher job found {} pending/failed events to publish", pendingEvents.size());
        for (LocalOutboxEventEntity event : pendingEvents) {
            try {
                outboxEventPublisher.deliverEvent(event.getId());
            } catch (Exception e) {
                log.error("Error in outbox publisher job for event ID: {}", event.getId(), e);
            }
        }
    }
}
