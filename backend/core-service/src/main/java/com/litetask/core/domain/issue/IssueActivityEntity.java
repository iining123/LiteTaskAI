package com.litetask.core.domain.issue;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * Change/activity log row for an issue.
 *
 * <p>Maps the {@code issue_activities} table. Each row records one change made to an issue (who,
 * when, what changed, and the old/new values), so issue history can be reconstructed.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issue_activities")
public class IssueActivityEntity extends BaseEntity {
    /** The issue this activity entry belongs to. */
    private UUID issueId;
    /** User who performed the change. */
    private UUID actorId;
    /** Kind of change recorded. */
    private String activityType;
    /** Previous value of the changed field, when applicable. */
    private String oldValue;
    /** New value of the changed field, when applicable. */
    private String newValue;
    /** Extra context associated with the activity. */
    private String metadata;
}
