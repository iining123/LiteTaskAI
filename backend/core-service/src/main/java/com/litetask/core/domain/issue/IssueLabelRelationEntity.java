package com.litetask.core.domain.issue;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * Label-issue mapping row.
 *
 * <p>Maps the {@code issue_label_relations} table: a many-to-many join between issues and
 * {@code issue_labels}, with one row per label applied to an issue.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issue_label_relations")
public class IssueLabelRelationEntity extends BaseEntity {
    /** Issue the label is applied to. */
    private UUID issueId;
    /** Label applied to the issue. */
    private UUID labelId;
}
