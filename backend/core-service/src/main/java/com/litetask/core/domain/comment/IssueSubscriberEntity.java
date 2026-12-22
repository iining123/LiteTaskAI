package com.litetask.core.domain.comment;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * Subscription of a user to an issue. Maps the {@code issue_subscribers} table; records the
 * subscribed user together with the {@link SubscribeSource} that first created the subscription.
 * {@code UNIQUE(issue_id, user_id)} makes any later subscribe call a no-op.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issue_subscribers")
public class IssueSubscriberEntity extends BaseEntity {
    /** ID of the issue being subscribed to. */
    private UUID issueId;
    /** ID of the subscribed user. */
    private UUID userId;
    /** The reason the subscription was created (see {@link SubscribeSource}). */
    private SubscribeSource source;
}
