package com.litetask.core.application.comment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.core.domain.comment.IssueSubscriberEntity;
import com.litetask.core.domain.comment.SubscribeSource;
import com.litetask.core.infrastructure.mapper.IssueSubscriberMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.UUID;

/**
 * Manages the issue-subscriber ledger ({@code issue_subscribers}) that tracks who is notified about an
 * issue's activity. The commenter is subscribed when they comment (source {@code COMMENTER}) and every
 * valid mention is subscribed (source {@code MENTIONED}) so {@code @mention} notifications can be routed
 * to the issue's subscribers.
 *
 * <p>Subscription is idempotent: {@code issue_subscribers} enforces {@code UNIQUE(issue_id, user_id)},
 * so the first {@link SubscribeSource} that subscribes a user wins and later calls are no-ops. The
 * service itself is not transactional - it is invoked from within the caller's transaction, e.g. the
 * {@code @Transactional} comment use-cases in {@link CommentApplicationService}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SubscriberService {

    private final IssueSubscriberMapper issueSubscriberMapper;

    /**
     * Idempotently subscribes a user to an issue. issue_subscribers enforces
     * UNIQUE(issue_id, user_id), so a user's first subscription source wins
     * and repeated calls are no-ops.
     */
    public void subscribe(UUID issueId, UUID userId, SubscribeSource source) {
        if (issueId == null || userId == null) {
            return;
        }
        Long existing = issueSubscriberMapper.selectCount(
                Wrappers.<IssueSubscriberEntity>lambdaQuery()
                        .eq(IssueSubscriberEntity::getIssueId, issueId)
                        .eq(IssueSubscriberEntity::getUserId, userId)
        );
        if (existing != null && existing > 0) {
            return;
        }
        IssueSubscriberEntity subscriber = new IssueSubscriberEntity();
        subscriber.setId(UUID.randomUUID());
        subscriber.setIssueId(issueId);
        subscriber.setUserId(userId);
        subscriber.setSource(source);
        issueSubscriberMapper.insert(subscriber);
    }

    /**
     * Idempotently subscribes each user in {@code userIds} to the issue (see {@link #subscribe}).
     * No-op when {@code userIds} is null or empty.
     */
    public void subscribeMany(UUID issueId, Collection<UUID> userIds, SubscribeSource source) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        for (UUID userId : userIds) {
            subscribe(issueId, userId, source);
        }
    }
}
