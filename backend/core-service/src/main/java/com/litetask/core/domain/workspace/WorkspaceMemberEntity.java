package com.litetask.core.domain.workspace;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import com.litetask.core.domain.permission.WorkspaceRole;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import java.util.UUID;

/**
 * Workspace membership entity mapping the {@code core.workspace_members} table.
 *
 * <p>Associates a user with a workspace and records their role; unique per
 * ({@code workspace_id}, {@code user_id}).
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("workspace_members")
public class WorkspaceMemberEntity extends BaseEntity {
    /** Id of the workspace the user belongs to. */
    private UUID workspaceId;
    /** Id of the member user. */
    private UUID userId;
    /** Role of the user within the workspace. */
    private WorkspaceRole role;
}
