package com.litetask.core.domain.project;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import com.litetask.core.domain.permission.ProjectRole;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import java.util.UUID;

/**
 * Project membership row.
 *
 * <p>Maps the {@code project_members} table: a many-to-many join between projects and users, with
 * one row per member carrying the member's {@link ProjectRole} within the project.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("project_members")
public class ProjectMemberEntity extends BaseEntity {
    /** Project the user is a member of. */
    private UUID projectId;
    /** User who is a member of the project. */
    private UUID userId;
    /** Role the member holds within the project. */
    private ProjectRole role;
}
