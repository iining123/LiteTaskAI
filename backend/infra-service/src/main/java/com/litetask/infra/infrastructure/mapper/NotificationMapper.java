package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.infra.domain.notification.NotificationEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link NotificationEntity}, persisted in the {@code notifications} table.
 * <p>
 * Backs user-facing notifications for issue assignment, comments and state changes.
 * {@link #insertOnConflictIgnore} provides database-level dedup for event-driven sends; the
 * {@code delete*} methods are purge-derived-data cleanup (plan §3.6 / §9.4) that physically removes
 * notifications once their target resource is gone.
 */
@Mapper
public interface NotificationMapper extends BaseMapper<NotificationEntity> {

    /**
     * Inserts a notification, atomically no-op'ing on the unique constraint
     * {@code (event_id, receiver_id, type)} so concurrent duplicate event processing cannot create
     * duplicate notifications. Returns 1 if inserted, 0 if a duplicate already existed.
     *
     * <p>Timestamps are set by the caller — the {@code AuditMetaObjectHandler} only applies to
     * MyBatis-Plus insert methods, not raw {@code @Insert}.
     */
    @Insert("INSERT INTO notifications (id, receiver_id, type, title, content, target_type, "
            + "target_id, workspace_id, project_id, actor_id, read, read_at, event_id, "
            + "created_at, updated_at) "
            + "VALUES (#{id}, #{receiverId}, #{type}, #{title}, #{content}, #{targetType}, "
            + "#{targetId}, #{workspaceId}, #{projectId}, #{actorId}, #{readFlag}, #{readAt}, "
            + "#{eventId}, #{createdAt}, #{updatedAt}) "
            + "ON CONFLICT (event_id, receiver_id, type) DO NOTHING")
    int insertOnConflictIgnore(NotificationEntity entity);

    // --- purge-derived-data cleanup (plan §3.6 / §9.4) ---
    // Raw SQL (no Wrapper) so these run without the MyBatis-Plus lambda cache and are unit-testable.
    // Physical deletes - the target resource is gone, so the notification is stale.

    /** Physically deletes all notifications scoped to a purged workspace. */
    @Delete("DELETE FROM notifications WHERE workspace_id = #{workspaceId}")
    int deleteByWorkspace(@Param("workspaceId") UUID workspaceId);

    /** Physically deletes all notifications scoped to a purged project. */
    @Delete("DELETE FROM notifications WHERE project_id = #{projectId}")
    int deleteByProject(@Param("projectId") UUID projectId);

    /** Physically deletes notifications targeting a purged issue. */
    @Delete("DELETE FROM notifications WHERE target_type = 'ISSUE' AND target_id = #{issueId}")
    int deleteByIssueTarget(@Param("issueId") UUID issueId);
}
