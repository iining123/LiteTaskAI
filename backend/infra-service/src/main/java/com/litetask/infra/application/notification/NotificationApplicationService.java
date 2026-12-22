package com.litetask.infra.application.notification;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.notification.NotificationEntity;
import com.litetask.infra.domain.notification.NotificationType;
import com.litetask.infra.dto.event.CommentNotificationPayload;
import com.litetask.infra.dto.event.IssueNotificationPayload;
import com.litetask.infra.dto.response.NotificationResponse;
import com.litetask.infra.infrastructure.mapper.NotificationMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Creates, stores, and serves in-app notifications for users.
 *
 * <p>Consumes {@code notification.#} MQ events (via
 * {@link com.litetask.infra.infrastructure.mq.NotificationConsumer}) for issue assignment, comment
 * mentions, and issue state changes, and creates one notification per affected recipient. The acting
 * user is excluded and null/duplicate recipients are dropped. Each notification is persisted as a
 * {@link NotificationEntity} with an idempotent {@code ON CONFLICT (event_id, receiver_id, type)}
 * insert, and the event is acknowledged through the {@link ConsumedEventService} ledger so a
 * redelivered event creates nothing extra.
 *
 * <p>Delivery is in-app: users read their own notifications via {@link #listNotifications} and
 * {@link #countUnread}, and mark them read individually or all at once via {@link #markRead} /
 * {@link #markAllRead}, tracked by the entity's {@code read_flag}/{@code read_at}. Email dispatch is
 * a separate path ({@code email.#} events handled by the email application service), not this class.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationApplicationService {

    private static final String TARGET_ISSUE = "ISSUE";
    private static final String TARGET_COMMENT = "COMMENT";

    private final NotificationMapper notificationMapper;
    private final ConsumedEventService consumedEventService;

    // --- consumers ---

    @Transactional
    public void consumeIssueAssigned(UUID eventId, IssueNotificationPayload payload) {
        if (consumedEventService.alreadyConsumed(eventId, RabbitMQConfig.NOTIFICATION_CONSUMER)) {
            log.info("Skipping duplicate notification.issue.assigned eventId={}", eventId);
            return;
        }
        int created = createForRecipients(
                payload.assigneeIds(),
                payload.actorId(),
                NotificationType.ISSUE_ASSIGNED,
                "You were assigned to an issue",
                payload.title(),
                TARGET_ISSUE,
                payload.issueId(),
                payload.workspaceId(),
                payload.projectId(),
                payload.actorId(),
                eventId
        );
        consumedEventService.markConsumed(eventId, RabbitMQConfig.NOTIFICATION_CONSUMER, "notification.issue.assigned");
        log.info("Created {} notifications for notification.issue.assigned eventId={}", created, eventId);
    }

    @Transactional
    public void consumeCommentMentioned(UUID eventId, CommentNotificationPayload payload) {
        if (consumedEventService.alreadyConsumed(eventId, RabbitMQConfig.NOTIFICATION_CONSUMER)) {
            log.info("Skipping duplicate notification.comment.mentioned eventId={}", eventId);
            return;
        }
        int created = createForRecipients(
                payload.mentionedUserIds(),
                payload.actorId(),
                NotificationType.COMMENT_MENTIONED,
                "You were mentioned in a comment",
                firstLine(payload.content()),
                TARGET_COMMENT,
                payload.commentId(),
                payload.workspaceId(),
                payload.projectId(),
                payload.actorId(),
                eventId
        );
        consumedEventService.markConsumed(eventId, RabbitMQConfig.NOTIFICATION_CONSUMER, "notification.comment.mentioned");
        log.info("Created {} notifications for notification.comment.mentioned eventId={}", created, eventId);
    }

    @Transactional
    public void consumeIssueStateChanged(UUID eventId, IssueNotificationPayload payload) {
        if (consumedEventService.alreadyConsumed(eventId, RabbitMQConfig.NOTIFICATION_CONSUMER)) {
            log.info("Skipping duplicate notification.issue.state.changed eventId={}", eventId);
            return;
        }
        int created = createForRecipients(
                payload.assigneeIds(),
                payload.actorId(),
                NotificationType.ISSUE_STATE_CHANGED,
                "The state of an issue you are assigned to changed",
                payload.title(),
                TARGET_ISSUE,
                payload.issueId(),
                payload.workspaceId(),
                payload.projectId(),
                payload.actorId(),
                eventId
        );
        consumedEventService.markConsumed(eventId, RabbitMQConfig.NOTIFICATION_CONSUMER, "notification.issue.state.changed");
        log.info("Created {} notifications for notification.issue.state.changed eventId={}", created, eventId);
    }

    // --- query / read APIs (scoped to the current user) ---

    @Transactional(readOnly = true)
    public PageResult<NotificationResponse> listNotifications(int page, int size) {
        UUID userId = requireCurrentUser().getUserId();

        Page<NotificationEntity> pageParam = new Page<>(page, size);
        Page<NotificationEntity> result = notificationMapper.selectPage(
                pageParam,
                Wrappers.<NotificationEntity>lambdaQuery()
                        .eq(NotificationEntity::getReceiverId, userId)
                        .orderByDesc(NotificationEntity::getCreatedAt)
        );
        List<NotificationResponse> items = result.getRecords().stream().map(this::toResponse).toList();
        return PageResult.of(items, page, size, result.getTotal());
    }

    @Transactional(readOnly = true)
    public long countUnread() {
        UUID userId = requireCurrentUser().getUserId();
        Long count = notificationMapper.selectCount(
                Wrappers.<NotificationEntity>lambdaQuery()
                        .eq(NotificationEntity::getReceiverId, userId)
                        .eq(NotificationEntity::getReadFlag, false)
        );
        return count != null ? count : 0L;
    }

    @Transactional
    public void markRead(UUID notificationId) {
        UUID userId = requireCurrentUser().getUserId();
        NotificationEntity entity = notificationMapper.selectOne(
                Wrappers.<NotificationEntity>lambdaQuery()
                        .eq(NotificationEntity::getId, notificationId)
                        .eq(NotificationEntity::getReceiverId, userId)
        );
        if (entity == null) {
            throw new BizException(InfraErrorCode.NOTIFICATION_NOT_FOUND);
        }
        if (Boolean.TRUE.equals(entity.getReadFlag())) {
            return;
        }
        entity.setReadFlag(true);
        entity.setReadAt(LocalDateTime.now());
        notificationMapper.updateById(entity);
    }

    @Transactional
    public int markAllRead() {
        UUID userId = requireCurrentUser().getUserId();
        return notificationMapper.update(null,
                Wrappers.<NotificationEntity>lambdaUpdate()
                        .eq(NotificationEntity::getReceiverId, userId)
                        .eq(NotificationEntity::getReadFlag, false)
                        .set(NotificationEntity::getReadFlag, true)
                        .set(NotificationEntity::getReadAt, LocalDateTime.now())
        );
    }

    // --- helpers ---

    /**
     * Inserts one notification per recipient (after dropping nulls/dupes and the actor, so a user
     * never gets notified about their own action).
     */
    private int createForRecipients(List<UUID> rawRecipientIds, UUID actorId, NotificationType type,
                                    String title, String content, String targetType, UUID targetId,
                                    UUID workspaceId, UUID projectId, UUID notificationActorId, UUID eventId) {
        LinkedHashSet<UUID> recipients = new LinkedHashSet<>();
        if (rawRecipientIds != null) {
            rawRecipientIds.stream().filter(Objects::nonNull).forEach(recipients::add);
        }
        if (actorId != null) {
            recipients.remove(actorId);
        }
        int created = 0;
        LocalDateTime now = LocalDateTime.now();
        for (UUID receiverId : recipients) {
            NotificationEntity entity = new NotificationEntity();
            entity.setId(UUID.randomUUID());
            entity.setReceiverId(receiverId);
            entity.setType(type.name());
            entity.setTitle(title);
            entity.setContent(content);
            entity.setTargetType(targetType);
            entity.setTargetId(targetId);
            entity.setWorkspaceId(workspaceId);
            entity.setProjectId(projectId);
            entity.setActorId(notificationActorId);
            entity.setReadFlag(false);
            entity.setEventId(eventId);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            // ON CONFLICT (event_id, receiver_id, type) DO NOTHING — a concurrent duplicate
            // insert for the same event/receiver/type is an atomic no-op rather than a poison
            // exception that would roll back the whole batch.
            created += notificationMapper.insertOnConflictIgnore(entity);
        }
        return created;
    }

    private NotificationResponse toResponse(NotificationEntity e) {
        return new NotificationResponse(
                e.getId(),
                e.getType(),
                e.getTitle(),
                e.getContent(),
                e.getTargetType(),
                e.getTargetId(),
                e.getWorkspaceId(),
                e.getProjectId(),
                e.getActorId(),
                Boolean.TRUE.equals(e.getReadFlag()),
                e.getReadAt(),
                e.getCreatedAt()
        );
    }

    private String firstLine(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        int nl = trimmed.indexOf('\n');
        return nl > 0 ? trimmed.substring(0, nl) : trimmed;
    }

    private CurrentUser requireCurrentUser() {
        CurrentUser currentUser = UserContextHolder.get();
        if (currentUser == null || currentUser.getUserId() == null) {
            throw new BizException(InfraErrorCode.UNAUTHORIZED);
        }
        return currentUser;
    }
}
