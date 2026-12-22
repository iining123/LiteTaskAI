package com.litetask.core.domain.issue;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * Assignee mapping row linking an issue to a user.
 *
 * <p>Maps the {@code issue_assignees} table: a many-to-many join between issues and users, with one
 * row per assignee of an issue.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issue_assignees")
public class IssueAssigneeEntity extends BaseEntity {
    /** The issue being assigned. */
    private UUID issueId;
    /** The user assigned to the issue. */
    private UUID userId;
}
